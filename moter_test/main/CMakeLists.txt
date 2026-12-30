idf_component_register(
    SRCS "eq_mount_control.c"
    PRIV_REQUIRES esp_driver_gpio esp_driver_gptimer esp_driver_uart esp_rom esp_timer
)
