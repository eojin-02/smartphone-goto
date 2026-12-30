/* ESP32 / ESP-IDF 6: assembled RA + DEC mount commissioning.
 * BTT TMC2209 V1.3 standalone: MS1=3V3, MS2=GND (1/32).
 * RA: 12T -> 57T / 11T -> fixed 70T. DEC: 20T -> 80T.
 * Boot: stopped, holding torque enabled. Type eq to start tracking.
 * Driver current is set in hardware, not by this firmware.
 */
#include <ctype.h>
#include <errno.h>
#include <math.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "driver/gpio.h"
#include "driver/gptimer.h"
#include "driver/uart.h"
#include "esp_err.h"
#include "esp_rom_sys.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#define RA_RATIO ((57.0 / 12.0) * (70.0 / 11.0))
#define DEC_RATIO (80.0 / 20.0)
#define FULL_STEPS_PER_REV 400
#define MICROSTEPS 32
#define RA_POSITIVE_DIR_LEVEL 1
#define DEC_POSITIVE_DIR_LEVEL 1
#define CONTROL_INTERVAL_MS 20
#define MIN_STEP_PERIOD_US 25
#define MOTOR_ACCEL_RPM_PER_SECOND 5.0
#define MIN_OUTPUT_RPM 0.000001
#define STEP_HIGH_US 5
#define SLEW_MOTOR_RPM 30.0
#define SLEW_ACCEL 10.0

static const double SIDEREAL_SECONDS = 86164.09054;
static portMUX_TYPE timing_lock = portMUX_INITIALIZER_UNLOCKED;

typedef struct {
    const char *name;
    gpio_num_t step, dir, enable;
    double ratio;
    int positive_dir;
    gptimer_handle_t timer;
    // Main-loop-owned state. Only the main loop starts/stops the timer.
    bool running;
    double current_rpm, target_rpm;
    // Callback/main-loop shared state: protected by timing_lock.
    bool active, fault;
    int step_sign;
    uint32_t whole_us, fractional_us, remainder;
    uint32_t late_events;
    int64_t commanded_steps;
    bool limited;
    int64_t end_step;
} axis_t;

static axis_t axes[] = {
    {.name = "RA", .step = GPIO_NUM_18, .dir = GPIO_NUM_21,
     .enable = GPIO_NUM_4, .ratio = RA_RATIO, .positive_dir = RA_POSITIVE_DIR_LEVEL},
    {.name = "DEC", .step = GPIO_NUM_25, .dir = GPIO_NUM_26,
     .enable = GPIO_NUM_27, .ratio = DEC_RATIO, .positive_dir = DEC_POSITIVE_DIR_LEVEL},
};
static bool holding_enabled;
static struct {
    bool active, resume_tracking;
    int64_t travel[2];
    int64_t sky_start_us, sky_target_step;
    double motor_turns, speed;
} slew;
static struct {
    bool valid;
    int64_t time_us, origin[2];
    double ra_hours, dec_deg;
} reference;

static void checked(esp_err_t error)
{
    if (error != ESP_OK) {
        for (unsigned i = 0; i < 2; ++i) gpio_set_level(axes[i].enable, 1);
        ESP_ERROR_CHECK(error);
    }
}

// Caller holds timing_lock. Q32 residual distributes fractional microseconds.
// No floating-point calculations are performed in the interrupt callback.
static uint32_t next_interval(axis_t *axis)
{
    const uint64_t sum = (uint64_t)axis->remainder + axis->fractional_us;
    axis->remainder = (uint32_t)sum;
    return axis->whole_us + (uint32_t)(sum >> 32);
}

static bool step_callback(gptimer_handle_t timer,
                          const gptimer_alarm_event_data_t *event, void *context)
{
    axis_t *axis = context;
    portENTER_CRITICAL_ISR(&timing_lock);
    if (!axis->active) {
        portEXIT_CRITICAL_ISR(&timing_lock);
        return false;
    }
    portEXIT_CRITICAL_ISR(&timing_lock);

    gpio_set_level(axis->step, 1);
    esp_rom_delay_us(STEP_HIGH_US);
    gpio_set_level(axis->step, 0);

    uint64_t now = 0;
    const esp_err_t read_error = gptimer_get_raw_count(timer, &now);
    portENTER_CRITICAL_ISR(&timing_lock);
    axis->commanded_steps += axis->step_sign;
    if (axis->limited && axis->commanded_steps == axis->end_step)
        axis->active = false;
    if (!axis->active) {
        portEXIT_CRITICAL_ISR(&timing_lock);
        return false;
    }
    const uint32_t interval = next_interval(axis);
    uint64_t next = event->alarm_value + interval;
    if (next <= now + 10) {
        // Do not emit a burst of catch-up pulses after an interrupt overrun.
        next = now + interval;
        axis->late_events++;
    }
    const gptimer_alarm_config_t alarm = {.alarm_count = next};
    const esp_err_t alarm_error = gptimer_set_alarm_action(timer, &alarm);
    if (read_error != ESP_OK || alarm_error != ESP_OK) {
        axis->active = false;
        axis->fault = true;
        gpio_set_level(axis->enable, 1);
    }
    portEXIT_CRITICAL_ISR(&timing_lock);
    return false;
}

static void stop_axis(axis_t *axis)
{
    portENTER_CRITICAL(&timing_lock);
    axis->active = false;
    axis->limited = false;
    portEXIT_CRITICAL(&timing_lock);
    if (axis->running) {
        checked(gptimer_stop(axis->timer));
        axis->running = false;
    }
    checked(gpio_set_level(axis->step, 0));
    axis->current_rpm = 0;
    axis->target_rpm = 0;
}

static void stop_all(void)
{
    slew.active = false;
    for (unsigned i = 0; i < 2; ++i) stop_axis(&axes[i]);
}

static void apply_speed(axis_t *axis, double rpm)
{
    if (rpm == 0) {
        const double saved_target = axis->target_rpm;
        stop_axis(axis);
        axis->target_rpm = saved_target;
        return;
    }
    const double steps = FULL_STEPS_PER_REV * MICROSTEPS * axis->ratio;
    const double period = 60000000.0 / (steps * fabs(rpm));
    const uint64_t q32 = (uint64_t)(period * 4294967296.0 + 0.5);
    portENTER_CRITICAL(&timing_lock);
    axis->whole_us = (uint32_t)(q32 >> 32);
    axis->fractional_us = (uint32_t)q32;
    portEXIT_CRITICAL(&timing_lock);

    if (!axis->running) {
        const int direction = rpm > 0 ? axis->positive_dir : !axis->positive_dir;
        checked(gpio_set_level(axis->dir, direction));
        esp_rom_delay_us(20);
        checked(gptimer_set_raw_count(axis->timer, 0));
        portENTER_CRITICAL(&timing_lock);
        axis->remainder = 0;
        axis->step_sign = rpm > 0 ? 1 : -1;
        axis->active = true;
        const uint32_t first = next_interval(axis);
        portEXIT_CRITICAL(&timing_lock);
        const gptimer_alarm_config_t alarm = {.alarm_count = first};
        checked(gptimer_set_alarm_action(axis->timer, &alarm));
        checked(gptimer_start(axis->timer));
        axis->running = true;
    }
    axis->current_rpm = rpm;
}

static double steps_per_degree(const axis_t *axis)
{
    return FULL_STEPS_PER_REV * MICROSTEPS * axis->ratio / 360.0;
}

static void positions(int64_t count[2])
{
    portENTER_CRITICAL(&timing_lock);
    for (unsigned i = 0; i < 2; ++i) count[i] = axes[i].commanded_steps;
    portEXIT_CRITICAL(&timing_lock);
}

static void start_slew(double ra_deg, double dec_deg, bool track_after)
{
    const double degrees[] = {ra_deg, dec_deg};
    stop_all();
    slew.motor_turns = 0;
    slew.speed = 0;
    slew.resume_tracking = track_after;
    for (unsigned i = 0; i < 2; ++i) {
        axis_t *axis = &axes[i];
        const int64_t steps = llround(degrees[i] * steps_per_degree(axis));
        slew.travel[i] = steps;
        axis->end_step = axis->commanded_steps + steps;
        axis->limited = steps != 0;
        const double turns = fabs((double)steps) / (FULL_STEPS_PER_REV * MICROSTEPS);
        slew.motor_turns = fmax(slew.motor_turns, turns);
    }
    slew.active = true;
    printf("Slew RA %+.4f deg, DEC %+.4f deg. Use stop to cancel.\r\n", ra_deg, dec_deg);
}

static void service_slew(double dt)
{
    int64_t count[2];
    positions(count);
    double remaining = 0;
    for (unsigned i = 0; i < 2; ++i) {
        if (!slew.travel[i]) continue;
        const double fraction = (double)(axes[i].end_step - count[i]) / slew.travel[i];
        remaining = fmax(remaining, fraction);
    }
    if (remaining == 0) {
        if (slew.resume_tracking) {
            const double seconds = (esp_timer_get_time() - slew.sky_start_us) / 1000000.0;
            const int64_t target = slew.sky_target_step +
                llround(seconds * 360.0 * steps_per_degree(&axes[0]) / SIDEREAL_SECONDS);
            if (target - count[0] > 1) {
                // The sky continued moving during the slew. Close the residual
                // before switching to the normal sidereal pulse train.
                start_slew((target - count[0]) / steps_per_degree(&axes[0]), 0, true);
                return;
            }
        }
        stop_all();
        if (slew.resume_tracking) axes[0].target_rpm = 60.0 / SIDEREAL_SECONDS;
        printf("\r\nSlew complete. %s\r\nmount> ", slew.resume_tracking ? "EQ tracking" : "Holding");
        fflush(stdout);
        return;
    }
    // Both axes follow the same fraction of travel. Brake using the remaining
    // motor turns, with a slow final approach and an exact pulse cutoff in the ISR.
    const double brake = sqrt(120.0 * SLEW_ACCEL * slew.motor_turns * remaining);
    const double desired = fmax(0.2, fmin(SLEW_MOTOR_RPM, brake));
    const double change = SLEW_ACCEL * dt;
    slew.speed += fmax(-change, fmin(change, desired - slew.speed));
    for (unsigned i = 0; i < 2; ++i) {
        axis_t *axis = &axes[i];
        if (!slew.travel[i] || count[i] == axis->end_step) continue;
        const double rpm = slew.speed * slew.travel[i] /
            (slew.motor_turns * FULL_STEPS_PER_REV * MICROSTEPS * axis->ratio);
        axis->target_rpm = rpm;
        apply_speed(axis, rpm);
    }
}

static void service_axes(double dt)
{
    bool fault = false;
    portENTER_CRITICAL(&timing_lock);
    for (unsigned i = 0; i < 2; ++i) fault |= axes[i].fault;
    portEXIT_CRITICAL(&timing_lock);
    if (fault) {
        stop_all();
        for (unsigned i = 0; i < 2; ++i) gpio_set_level(axes[i].enable, 1);
        holding_enabled = false;
        return; // A timer fault requires reset; enable command cannot clear it.
    }
    if (!holding_enabled) return;
    if (dt > 0.1) dt = 0.1;
    if (slew.active) {
        service_slew(dt);
        return;
    }
    for (unsigned i = 0; i < 2; ++i) {
        axis_t *axis = &axes[i];
        double target = axis->target_rpm;
        const double current = axis->current_rpm;
        if (target == current) continue;
        // Reverse only after decelerating to zero and stopping the timer.
        if (current * target < 0) target = 0;
        const double increment = MOTOR_ACCEL_RPM_PER_SECOND / axis->ratio * dt;
        double updated = target;
        if (fabs(target - current) > increment)
            updated = current + (target > current ? increment : -increment);
        // Avoid an almost-zero ramp intermediate, whose period could overflow.
        if (fabs(updated) < MIN_OUTPUT_RPM) updated = 0;
        apply_speed(axis, updated);
    }
}

static void print_status(void)
{
    if (slew.active) printf("GOTO active.\r\n");
    printf("\r\nHolding: %s; no encoder, no homing/limit switches.\r\n",
           holding_enabled ? "ON" : "OFF");
    for (unsigned i = 0; i < 2; ++i) {
        axis_t *axis = &axes[i];
        portENTER_CRITICAL(&timing_lock);
        const int64_t count = axis->commanded_steps;
        const uint32_t late = axis->late_events;
        const bool fault = axis->fault;
        portEXIT_CRITICAL(&timing_lock);
        printf("%s ratio %.9f:1, current %.9f / target %.9f output RPM, "
               "motor %.6f RPM, DIR+=%d, pulses=%lld, overruns=%lu, fault=%d\r\n",
               axis->name, axis->ratio, axis->current_rpm, axis->target_rpm,
               axis->current_rpm * axis->ratio, axis->positive_dir,
               (long long)count, (unsigned long)late, fault);
    }
}

static double max_output_rpm(const axis_t *axis)
{
    return 60000000.0 /
        (FULL_STEPS_PER_REV * MICROSTEPS * axis->ratio * MIN_STEP_PERIOD_US);
}

static void print_help(void)
{
    printf("\r\nCommands (115200 baud, Enter to submit):\r\n"
           " eq / 1        RA 1x sidereal; DEC stopped and held\r\n"
           " track 10      RA 10x sidereal; DEC stopped and held\r\n"
           " 10 / 100      alias for track multiplier\r\n"
           " ra 0.05       RA output RPM (+/-%.2f)\r\n"
           " dec -0.05     DEC output RPM (+/-%.2f)\r\n"
           " rpm 0.05      alias for ra 0.05\r\n"
           " re-eq / re-1  reverse RA sidereal tracking\r\n"
           " re-track 10 / re-10   reverse RA tracking at 10x\r\n"
           " re-ra 0.05 / re-dec 0.05 / re-rpm 0.05   reverse output RPM\r\n"
           " re- commands take nonnegative speeds; dir settings stay in effect\r\n"
           " stop / 0      immediate stop BOTH axes, holding remains on\r\n"
           " ra 0 / dec 0  immediate stop selected axis\r\n"
           " dir ra 0      positive DIR level 0 or 1 (axis must be stopped)\r\n"
           " dir dec 1     DEC positive DIR level (not saved across reset)\r\n"
           " disable       stop and release BOTH motors; support the load first\r\n"
           " enable        holding ON, remains stopped\r\n"
           " status / help\r\n"
           " goto 10 -5    relative RA/DEC degrees, then hold\r\n"
           " sync 5.5 20   set current sky RA hours and DEC degrees\r\n"
           " sky 5.6 22    slew to sky coordinates, then track\r\n"
           "Reset: stopped + holding ON. Manual rotation has no travel limit.\r\n",
           floor(max_output_rpm(&axes[0]) * 100) / 100,
           floor(max_output_rpm(&axes[1]) * 100) / 100);
}

static bool parse_number(const char *text, double *value)
{
    errno = 0;
    char *end;
    *value = strtod(text, &end);
    return end != text && !*end && !errno && isfinite(*value);
}

static axis_t *find_axis(const char *name)
{
    if (!strcmp(name, "ra")) return &axes[0];
    if (!strcmp(name, "dec")) return &axes[1];
    return NULL;
}

static bool set_target(axis_t *axis, double rpm)
{
    const double max_rpm = max_output_rpm(axis);
    if (!isfinite(rpm) || fabs(rpm) > max_rpm ||
        (rpm != 0 && fabs(rpm) < MIN_OUTPUT_RPM)) {
        printf("Invalid %s RPM: 0, or magnitude %.6f..%.2f\r\n",
               axis->name, MIN_OUTPUT_RPM, floor(max_rpm * 100) / 100);
        return false;
    }
    if (!holding_enabled) {
        printf("Motors released: use enable first.\r\n");
        return false;
    }
    if (rpm == 0) stop_axis(axis);
    else axis->target_rpm = rpm;
    return true;
}

static void track(double multiple, bool reverse)
{
    const double rpm = multiple * 60.0 / SIDEREAL_SECONDS;
    if (multiple < 0 || !isfinite(rpm)) {
        printf("Tracking multiplier must be nonnegative.\r\n");
        return;
    }
    if (set_target(&axes[0], reverse ? -rpm : rpm)) {
        stop_axis(&axes[1]);
        printf("Tracking %.6fx sidereal requested.\r\n", reverse ? -multiple : multiple);
        print_status();
    }
}

static void command(char *line)
{
    char *argv[4];
    unsigned argc = 0;
    char *save;
    for (char *token = strtok_r(line, " \t", &save); token;
         token = strtok_r(NULL, " \t", &save)) {
        if (argc == 4) { printf("Too many arguments.\r\n"); return; }
        argv[argc++] = token;
    }
    if (!argc) return;
    if (slew.active && strcmp(argv[0], "stop") && strcmp(argv[0], "0") &&
        strcmp(argv[0], "disable") && strcmp(argv[0], "status") && strcmp(argv[0], "help")) {
        printf("Slew active. Send stop first.\r\n");
        return;
    }
    if (argc == 3 && (!strcmp(argv[0], "goto") || !strcmp(argv[0], "sync") ||
                      !strcmp(argv[0], "sky"))) {
        double ra, dec;
        if (!holding_enabled || !parse_number(argv[1], &ra) || !parse_number(argv[2], &dec)) {
            printf("Enable motors and enter two finite coordinates.\r\n");
            return;
        }
        if (axes[1].running || axes[1].target_rpm != 0 ||
            (axes[0].target_rpm != 0 && axes[0].target_rpm != 60.0 / SIDEREAL_SECONDS)) {
            printf("Stop manual motion first.\r\n");
            return;
        }
        if (!strcmp(argv[0], "goto")) {
            if (fabs(ra) > 180 || fabs(dec) > 90) {
                printf("Relative degrees: RA +/-180, DEC +/-90.\r\n");
                return;
            }
            start_slew(ra, dec, false);
            return;
        }
        if (ra < 0 || ra >= 24 || fabs(dec) > 90) {
            printf("RA hours [0,24), DEC degrees [-90,90].\r\n");
            return;
        }
        if (!strcmp(argv[0], "sync")) {
            positions(reference.origin);
            reference.time_us = esp_timer_get_time();
            reference.ra_hours = ra;
            reference.dec_deg = dec;
            reference.valid = true;
            printf("Sky reference set.\r\n");
            return;
        }
        if (!reference.valid) {
            printf("Use sync on a centered star first.\r\n");
            return;
        }
        int64_t count[2];
        positions(count);
        slew.sky_start_us = esp_timer_get_time();
        const double elapsed = (slew.sky_start_us - reference.time_us) / 1000000.0;
        const double hour_angle = 360.0 * elapsed / SIDEREAL_SECONDS +
            15.0 * (reference.ra_hours - ra);
        const double delta_ra = remainder(hour_angle -
            (count[0] - reference.origin[0]) / steps_per_degree(&axes[0]), 360.0);
        const double delta_dec = dec - reference.dec_deg -
            (count[1] - reference.origin[1]) / steps_per_degree(&axes[1]);
        if (fabs(delta_dec) > 90) {
            printf("DEC move exceeds 90 degrees.\r\n");
            return;
        }
        start_slew(delta_ra, delta_dec, true);
        slew.sky_target_step = axes[0].end_step;
        return;
    }
    const bool reverse = strncmp(argv[0], "re-", 3) == 0;
    if (reverse) {
        argv[0] += 3;
        double multiplier;
        const bool valid = (argc == 1 && (!strcmp(argv[0], "eq") ||
                            parse_number(argv[0], &multiplier))) ||
                           (argc == 2 && (!strcmp(argv[0], "track") ||
                            !strcmp(argv[0], "rpm") || find_axis(argv[0])));
        if (!valid) {
            printf("Use re- with a motion command. Type help.\r\n");
            return;
        }
    }
    if (argc == 1) {
        if (!strcmp(argv[0], "help")) { print_help(); return; }
        if (!strcmp(argv[0], "status")) { print_status(); return; }
        if (!strcmp(argv[0], "eq")) { track(1, reverse); return; }
        if (!strcmp(argv[0], "stop") || !strcmp(argv[0], "0")) {
            stop_all(); print_status(); return;
        }
        if (!strcmp(argv[0], "disable")) {
            reference.valid = false;
            stop_all();
            for (unsigned i = 0; i < 2; ++i) checked(gpio_set_level(axes[i].enable, 1));
            holding_enabled = false;
            print_status(); return;
        }
        if (!strcmp(argv[0], "enable")) {
            portENTER_CRITICAL(&timing_lock);
            const bool fault = axes[0].fault || axes[1].fault;
            portEXIT_CRITICAL(&timing_lock);
            if (fault) { printf("Timer fault: reset required.\r\n"); return; }
            if (!holding_enabled) {
                stop_all();
                for (unsigned i = 0; i < 2; ++i) checked(gpio_set_level(axes[i].enable, 0));
                vTaskDelay(pdMS_TO_TICKS(300));
                holding_enabled = true;
            }
            print_status(); return;
        }
        double number;
        if (parse_number(argv[0], &number)) {
            if (number == 0) { stop_all(); print_status(); }
            else track(number, reverse);
            return;
        }
    }
    if (argc == 2) {
        double number;
        if (!parse_number(argv[1], &number)) {
            printf("Invalid number.\r\n"); return;
        }
        if (reverse && number < 0) {
            printf("Use a nonnegative speed with re-.\r\n");
            return;
        }
        if (!strcmp(argv[0], "track")) { track(number, reverse); return; }
        axis_t *axis = !strcmp(argv[0], "rpm") ? &axes[0] : find_axis(argv[0]);
        if (axis) {
            if (set_target(axis, reverse ? -number : number)) print_status();
            return;
        }
    }
    if (argc == 3 && !strcmp(argv[0], "dir")) {
        axis_t *axis = find_axis(argv[1]);
        double level;
        if (!axis || !parse_number(argv[2], &level) || (level != 0 && level != 1)) {
            printf("Use dir ra 0/1 or dir dec 0/1.\r\n"); return;
        }
        if (axis->running || axis->target_rpm != 0) {
            printf("Stop this axis before changing DIR.\r\n"); return;
        }
        axis->positive_dir = (int)level;
        reference.valid = false;
        print_status(); return;
    }
    printf("Invalid command. Type help.\r\n");
}

void app_main(void)
{
    for (unsigned i = 0; i < 2; ++i) {
        axis_t *axis = &axes[i];
        ESP_ERROR_CHECK(gpio_reset_pin(axis->enable));
        ESP_ERROR_CHECK(gpio_set_level(axis->enable, 1));
        ESP_ERROR_CHECK(gpio_set_direction(axis->enable, GPIO_MODE_OUTPUT));
    }
    for (unsigned i = 0; i < 2; ++i) {
        axis_t *axis = &axes[i];
        const gpio_config_t pins = {
            .pin_bit_mask = (1ULL << axis->step) | (1ULL << axis->dir),
            .mode = GPIO_MODE_OUTPUT,
        };
        checked(gpio_config(&pins));
        checked(gpio_set_level(axis->step, 0));
        checked(gpio_set_level(axis->dir, axis->positive_dir));
        const gptimer_config_t config = {
            .clk_src = GPTIMER_CLK_SRC_DEFAULT,
            .direction = GPTIMER_COUNT_UP, .resolution_hz = 1000000,
        };
        checked(gptimer_new_timer(&config, &axis->timer));
        const gptimer_event_callbacks_t callbacks = {.on_alarm = step_callback};
        checked(gptimer_register_event_callbacks(axis->timer, &callbacks, axis));
        checked(gptimer_enable(axis->timer));
    }
    checked(uart_driver_install(UART_NUM_0, 1024, 0, 0, NULL, 0));
    vTaskDelay(pdMS_TO_TICKS(1000));
    for (unsigned i = 0; i < 2; ++i) checked(gpio_set_level(axes[i].enable, 0));
    holding_enabled = true;
    vTaskDelay(pdMS_TO_TICKS(300));
    print_help();
    print_status();
    printf("mount> "); fflush(stdout);

    char line[96];
    size_t used = 0;
    bool overflow = false, last_cr = false;
    TickType_t previous_control = xTaskGetTickCount();
    while (true) {
        const TickType_t now = xTaskGetTickCount();
        if (now - previous_control >= pdMS_TO_TICKS(CONTROL_INTERVAL_MS)) {
            service_axes((now - previous_control) * portTICK_PERIOD_MS / 1000.0);
            previous_control = now;
        }
        uint8_t byte;
        if (uart_read_bytes(UART_NUM_0, &byte, 1, pdMS_TO_TICKS(CONTROL_INTERVAL_MS)) != 1)
            continue;
        if (byte == '\r' || byte == '\n') {
            if (byte == '\n' && last_cr) { last_cr = false; continue; }
            last_cr = byte == '\r';
            printf("\r\n"); line[used] = '\0';
            if (overflow) printf("Line too long: discarded.\r\n");
            else command(line);
            used = 0; overflow = false;
            printf("mount> ");
        } else {
            last_cr = false;
            if (byte == 8 || byte == 127) {
                if (used && !overflow) { --used; printf("\b \b"); }
            } else if (byte >= 32 && byte <= 126 && !overflow) {
                if (used < sizeof(line) - 1) { line[used++] = (char)byte; putchar(byte); }
                else overflow = true;
            }
        }
        fflush(stdout);
    }
}
