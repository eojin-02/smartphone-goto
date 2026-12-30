/*
 * RA축 17HM19-2004S / BTT TMC2209 V1.3 EQ 항성시 추적 테스트 (ESP-IDF 5.3 이상)
 *
 * VS Code에서 moter_test 폴더를 열어 ESP-IDF 확장으로 빌드한다.
 * 기본 타깃은 esp32다. 보드가 ESP32-S3라면 빌드 전에 esp32s3로 바꾼다.
 * 플래시할 때는 보드의 실제 COM 포트를 선택한다.
 *
 * STEP = GPIO18, DIR = GPIO21, ENABLE = GPIO4.
 * ENABLE은 10 kΩ으로 3V3에 풀업한다. VIO는 3V3에 연결한다.
 * MS1은 3V3, MS2는 GND: TMC2209 핀 설정 1/32 마이크로스텝.
 * BTT V1.3의 CLK는 GND, RX와 TX는 연결하지 않는다.
 * 이 시험은 STEP/DIR 단독 모드다. UART는 사용하지 않는다.
 * ESP32와 모터 전원의 GND를 공통으로 연결한다.
 * VMOT에는 별도 12 V를 공급하고, VMOT와 GND 사이에 100 µF / 25 V
 * 전해 커패시터를 모듈 가까이에 연결한다. 커패시터의 +는 VMOT에 연결한다.
 *
 * 모터 검정/초록은 A1/A2, 빨강/파랑은 B1/B2에 연결한다.
 * 전원을 끈 상태에서 모터 배선을 바꾼다. 모터 정격은 2 A/상이다.
 * 무부하 시작 전류는 0.6 A RMS를 목표로 모듈의 VREF를 설정한다.
 * 실제 감지 저항과 VREF 회로를 확인한다. A4988 전류 공식을 쓰지 않는다.
 *
 * 20T -> 100T 두 단의 RA 총감속비 25:1을 가정한다.
 * 현재 25:1 기준 항성시 1배속 설정이다.
 * 실제 3:1 기구에서 실행하면 출력축은 항성시 속도의 약 8.33배로 움직인다.
 * DEC는 기계적으로 고정한다.
 * RA_DIRECTION은 실제 감속기와 장착 방향에 맞춰 0 또는 1로 선택한다.
 */

#include <stdint.h>

#include "driver/gpio.h"
#include "driver/gptimer.h"
#include "esp_err.h"
#include "esp_log.h"
#include "esp_rom_sys.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#define STEP_GPIO   GPIO_NUM_18
#define DIR_GPIO    GPIO_NUM_21
#define ENABLE_GPIO GPIO_NUM_4

#define RA_DIRECTION 1

static const double SIDEREAL_DAY_SECONDS = 86164.09054;
static const unsigned MOTOR_STEPS_PER_REV = 400;
static const unsigned MICROSTEPS = 32;
static const double RA_REDUCTION_RATIO = 25.0;
static const double SPEED_MULTIPLIER = 1.0;

static bool send_ra_step(gptimer_handle_t timer,
                         const gptimer_alarm_event_data_t *event,
                         void *arg)
{
    (void)timer;
    (void)event;
    (void)arg;
    gpio_set_level(STEP_GPIO, 1);
    esp_rom_delay_us(5);
    gpio_set_level(STEP_GPIO, 0);
    return false;
}

void app_main(void)
{
    ESP_ERROR_CHECK(gpio_reset_pin(ENABLE_GPIO));
    ESP_ERROR_CHECK(gpio_set_level(ENABLE_GPIO, 1));
    ESP_ERROR_CHECK(gpio_set_direction(ENABLE_GPIO, GPIO_MODE_OUTPUT));

    const gpio_config_t outputs = {
        .pin_bit_mask = (1ULL << STEP_GPIO) | (1ULL << DIR_GPIO),
        .mode = GPIO_MODE_OUTPUT,
    };
    ESP_ERROR_CHECK(gpio_config(&outputs));
    ESP_ERROR_CHECK(gpio_set_level(STEP_GPIO, 0));
    ESP_ERROR_CHECK(gpio_set_level(DIR_GPIO, RA_DIRECTION));

    const double pulses_per_rev = MOTOR_STEPS_PER_REV * MICROSTEPS * RA_REDUCTION_RATIO;
    const uint64_t period_us = (uint64_t)(SIDEREAL_DAY_SECONDS * 1000000.0 /
                                        (pulses_per_rev * SPEED_MULTIPLIER) + 0.5);
    const gptimer_config_t timer_config = {
        .clk_src = GPTIMER_CLK_SRC_DEFAULT,
        .direction = GPTIMER_COUNT_UP,
        .resolution_hz = 1000000,
    };
    const gptimer_alarm_config_t alarm_config = {
        .alarm_count = period_us,
        .reload_count = 0,
        .flags.auto_reload_on_alarm = true,
    };
    const gptimer_event_callbacks_t callbacks = {.on_alarm = send_ra_step};
    gptimer_handle_t ra_timer;
    ESP_ERROR_CHECK(gptimer_new_timer(&timer_config, &ra_timer));
    ESP_ERROR_CHECK(gptimer_set_alarm_action(ra_timer, &alarm_config));
    ESP_ERROR_CHECK(gptimer_register_event_callbacks(ra_timer, &callbacks, NULL));
    ESP_ERROR_CHECK(gptimer_enable(ra_timer));

    vTaskDelay(pdMS_TO_TICKS(1000));
    ESP_ERROR_CHECK(gpio_set_level(ENABLE_GPIO, 0));
    vTaskDelay(pdMS_TO_TICKS(300));
    const esp_err_t result = gptimer_start(ra_timer);
    if (result != ESP_OK) {
        gpio_set_level(ENABLE_GPIO, 1);
        ESP_ERROR_CHECK(result);
    }
    ESP_LOGI("ra_tracking", "RA %.1f:1, %.1fx sidereal, 1/%u microstep, %.6f s/STEP, direction=%d",
             RA_REDUCTION_RATIO, SPEED_MULTIPLIER, MICROSTEPS,
             period_us / 1000000.0, RA_DIRECTION);
}
