// Denge Robotu v2 - robot firmware (ESP32 DevKit).
//
// Two-wheel self-balancing medicine-carrying robot: GY-9250 IMU, 2x N20 encoder gearmotors on a
// TB6612FNG, 2 VS1838B IR receivers for the dock beacon, contact-voltage and battery sense.
// Glove commands arrive over ESP-NOW, the phone app talks UDP over the robot's own Wi-Fi AP.
//
// Board: "ESP32 Dev Module" (esp32 core 3.x). No extra libraries.
// Files: config.h (pins, hardware), params.cpp (tunable gains), hw.cpp (drivers),
//        control.cpp (balance + docking), comms.cpp (serial / Wi-Fi / web / ESP-NOW), protocol.h (glove).
#include "config.h"
#include "params.h"
#include "control.h"
#include "comms.h"

void setup() {
  Serial.begin(115200);
  delay(200);
  Serial.println("\nDenge Robotu v2");
  // why the last run ended: BROWNOUT = the supply dipped (often when the motors start)
  static const char *RESET_NAMES[] = {"unknown", "power-on", "external pin", "software", "panic",
                                      "int watchdog", "task watchdog", "watchdog", "deep sleep",
                                      "BROWNOUT", "SDIO"};
  esp_reset_reason_t rr = esp_reset_reason();
  Serial.printf("Reset reason: %s\n", (unsigned)rr < sizeof(RESET_NAMES) / sizeof(RESET_NAMES[0]) ? RESET_NAMES[rr] : "?");
  paramsLoad();
  controlStart(Serial);
  commsBegin();
  Serial.println("Hold the robot upright at its balance point to start balancing.");
}

void loop() {
  commsLoop();
  delay(2);
}
