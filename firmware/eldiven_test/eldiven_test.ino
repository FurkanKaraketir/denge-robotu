// Denge Robotu v2 - glove stand-in (any ESP32 board, no IMU needed).
//
// Sends exactly what the real glove (firmware/eldiven) sends: the current gesture as a 16-byte,
// zero-padded word (protocol.h), broadcast over ESP-NOW on channel 1, every 50 ms.
// Type a key in the serial monitor (115200) to change the gesture; it is held until the next key:
//   f = FORWARD  b = BACKWARD  l = LEFT  r = RIGHT  s = STOP (hand level)
#include <WiFi.h>
#include <esp_now.h>
#include <esp_wifi.h>
#include "protocol.h"

const uint8_t WIFI_CHANNEL = 1;     // must match the robot's config.h
// Broadcast reaches the robot without pairing. To talk to one robot only, put the MAC it prints at boot here.
uint8_t robotMac[6] = {0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF};

static CmdWord gesture = WORD_STOP;

static void readKey() {
  if (!Serial.available()) return;
  CmdWord w = WORD_NONE;
  switch (tolower(Serial.read())) {
    case 'f': w = WORD_FORWARD; break;
    case 'b': w = WORD_BACKWARD; break;
    case 'l': w = WORD_LEFT; break;
    case 'r': w = WORD_RIGHT; break;
    case 's': w = WORD_STOP; break;
    default: return;
  }
  gesture = w;
  Serial.printf("gesture %s\n", CMD_WORDS[gesture]);
}

void setup() {
  Serial.begin(115200);
  WiFi.mode(WIFI_STA);
  WiFi.disconnect();
  esp_wifi_set_channel(WIFI_CHANNEL, WIFI_SECOND_CHAN_NONE);
  if (esp_now_init() != ESP_OK) { Serial.println("ESP-NOW init failed"); return; }
  esp_now_peer_info_t peer = {};
  memcpy(peer.peer_addr, robotMac, 6);
  peer.channel = WIFI_CHANNEL;
  peer.ifidx = WIFI_IF_STA;
  esp_now_add_peer(&peer);
  Serial.println("Glove stand-in: f=FORWARD b=BACKWARD l=LEFT r=RIGHT s=STOP (held until the next key)");
}

void loop() {
  readKey();
  char msg[CMD_MSG_LEN];
  makeCmdMsg(msg, gesture);
  esp_now_send(robotMac, (const uint8_t *)msg, CMD_MSG_LEN);
  delay(50);
}
