/* RA 25:1, 400 steps/rev, 1/32. STEP18 DIR21 EN4.
 * Default sidereal tracking. ESP32 USB serial UART0: 115200 baud.
 * BTT TMC2209 V1.3 RX/TX stay unconnected. MS1=3V3 MS2=GND.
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
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#define STEP_GPIO GPIO_NUM_18
#define DIR_GPIO GPIO_NUM_21
#define ENABLE_GPIO GPIO_NUM_4
#define ROTATION_DIRECTION 1
static const double SIDEREAL_SECONDS = 86164.09054;
static const double PULSES_PER_OUTPUT_REV = 400.0 * 32.0 * 25.0;
static gptimer_handle_t timer;
static bool running;
static double multiplier;
static uint64_t period_us;
static bool on_step(gptimer_handle_t t, const gptimer_alarm_event_data_t *e, void *arg)
{
    (void)t; (void)e; (void)arg;
    gpio_set_level(STEP_GPIO, 1);
    esp_rom_delay_us(5);
    gpio_set_level(STEP_GPIO, 0);
    return false;
}
static void checked(esp_err_t result)
{
    if (result != ESP_OK) {
        gpio_set_level(ENABLE_GPIO, 1);
        ESP_ERROR_CHECK(result);
    }
}
static void status(void)
{
    printf("\r\nRA %.6fx sidereal, target %.9f output RPM, motor %.6f RPM\r\n",
           multiplier, multiplier * 60.0 / SIDEREAL_SECONDS,
           multiplier * 60.0 / SIDEREAL_SECONDS * 25.0);
    if (running) printf("STEP: %llu us, %.6f Hz; verify actual rotation visually.\r\n",
                        (unsigned long long)period_us, 1000000.0 / period_us);
    else printf("Stopped; holding torque remains enabled.\r\n");
}
static void set_speed(double value)
{
    if (!isfinite(value) || value < 0 || value * 60.0 / SIDEREAL_SECONDS > 20.0 ||
        (value > 0 && value < 0.001)) {
        printf("Invalid speed: 0=stop, or 0.001..%.6fx (max output 1 RPM).\r\n",
               SIDEREAL_SECONDS / 60.0);
        return;
    }
    if (running) { checked(gptimer_stop(timer)); running = false; }
    // Stop and reset before changing alarm to prevent an immediate extra pulse.
    checked(gptimer_set_raw_count(timer, 0));
    checked(gpio_set_level(STEP_GPIO, 0));
    multiplier = value;
    if (value > 0) {
        period_us = (uint64_t)(SIDEREAL_SECONDS * 1000000.0 /
                              (PULSES_PER_OUTPUT_REV * value) + 0.5);
        const gptimer_alarm_config_t alarm = {
            .alarm_count = period_us, .reload_count = 0,
            .flags.auto_reload_on_alarm = true,
        };
        checked(gptimer_set_alarm_action(timer, &alarm));
        checked(gptimer_start(timer));
        running = true;
    }
    status();
}
static void help(void)
{
    printf("\r\nCommands (Enter to submit):\r\n"
           "  1 / eq      sidereal tracking (boot default)\r\n"
           "  10 / 100    sidereal speed multiplier\r\n"
           "  rpm 0.1     output-disc RPM (0..1)\r\n"
           "  0 / stop    stop pulses, keep holding torque\r\n"
           "  status      show commanded speed\r\n"
           "  help        show commands\r\n"
           "Reset returns to 1x EQ. Speed changes apply immediately.\r\n");
}
static void command(char *line)
{
    while (isspace((unsigned char)*line)) ++line;
    char *tail = line + strlen(line);
    while (tail > line && isspace((unsigned char)tail[-1])) *--tail = '\0';
    if (!*line) return;
    if (!strcmp(line, "help")) { help(); return; }
    if (!strcmp(line, "status")) { status(); return; }
    if (!strcmp(line, "eq")) { set_speed(1); return; }
    if (!strcmp(line, "stop")) { set_speed(0); return; }
    bool rpm = !strncmp(line, "rpm ", 4);
    char *number = rpm ? line + 4 : line;
    char *end;
    errno = 0;
    double value = strtod(number, &end);
    if (end == number || *end || errno || !isfinite(value)) {
        printf("Invalid command. Type help.\r\n"); return;
    }
    set_speed(rpm ? value * SIDEREAL_SECONDS / 60.0 : value);
}
void app_main(void)
{
    ESP_ERROR_CHECK(gpio_reset_pin(ENABLE_GPIO));
    ESP_ERROR_CHECK(gpio_set_level(ENABLE_GPIO, 1));
    ESP_ERROR_CHECK(gpio_set_direction(ENABLE_GPIO, GPIO_MODE_OUTPUT));
    const gpio_config_t pins = {
        .pin_bit_mask = (1ULL << STEP_GPIO) | (1ULL << DIR_GPIO),
        .mode = GPIO_MODE_OUTPUT,
    };
    checked(gpio_config(&pins));
    checked(gpio_set_level(STEP_GPIO, 0));
    checked(gpio_set_level(DIR_GPIO, ROTATION_DIRECTION));
    const gptimer_config_t config = {
        .clk_src = GPTIMER_CLK_SRC_DEFAULT,
        .direction = GPTIMER_COUNT_UP, .resolution_hz = 1000000,
    };
    checked(gptimer_new_timer(&config, &timer));
    const gptimer_event_callbacks_t callbacks = {.on_alarm = on_step};
    checked(gptimer_register_event_callbacks(timer, &callbacks, NULL));
    checked(gptimer_enable(timer));
    checked(uart_driver_install(UART_NUM_0, 1024, 0, 0, NULL, 0));
    vTaskDelay(pdMS_TO_TICKS(1000));
    checked(gpio_set_level(ENABLE_GPIO, 0));
    vTaskDelay(pdMS_TO_TICKS(300));
    set_speed(1);
    help();
    printf("ra> "); fflush(stdout);
    char line[80];
    size_t used = 0;
    bool overflow = false, last_cr = false;
    while (true) {
        uint8_t byte;
        if (uart_read_bytes(UART_NUM_0, &byte, 1, pdMS_TO_TICKS(100)) != 1) continue;
        if (byte == '\r' || byte == '\n') {
            if (byte == '\n' && last_cr) { last_cr = false; continue; }
            last_cr = byte == '\r';
            printf("\r\n"); line[used] = '\0';
            if (overflow) printf("Line too long; discarded.\r\n");
            else command(line);
            used = 0; overflow = false;
            printf("ra> ");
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
