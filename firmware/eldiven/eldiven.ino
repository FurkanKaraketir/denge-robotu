// Denge Robotu v2 - eldiven (glove) firmware, written by the glove team. ESP32 + MPU6050 (SDA 21, SCL 22).
// Hand tilt -> FORWARD / BACKWARD / LEFT / RIGHT / STOP, sent as a 16-byte char array over ESP-NOW
// (broadcast, channel 1) every 50 ms. This is the command format every link uses (robot_esp32/protocol.h).
#include <Wire.h>
#include <math.h>
#include <WiFi.h>
#include <esp_now.h>
#include <esp_wifi.h>
#include <string.h>

#define MPU 0x68

// ESP-NOW broadcast adresi
uint8_t hedef[] = {
  0xFF, 0xFF, 0xFF,
  0xFF, 0xFF, 0xFF
};

float pitchZero = 0;
float rollZero = 0;

// Sag-sol ters cikarsa true yap
bool tersRoll = false;

bool hazir = false;

// MPU6050'den egim acilarini oku
bool aciOku(float &pitch, float &roll) {
  Wire.beginTransmission(MPU);
  Wire.write(0x3B);

  if (Wire.endTransmission(false) != 0)
    return false;

  if (Wire.requestFrom(MPU, 6) != 6)
    return false;

  int16_t ax = (Wire.read() << 8) | Wire.read();
  int16_t ay = (Wire.read() << 8) | Wire.read();
  int16_t az = (Wire.read() << 8) | Wire.read();

  pitch = atan2(
    -(float)ax,
    sqrt((float)ay * ay + (float)az * az)
  ) * 180.0 / PI;

  roll = atan2(
    (float)ay,
    (float)az
  ) * 180.0 / PI;

  return true;
}

// Komutu ESP-NOW ile gonder
void komutGonder(const char *komut) {
  char mesaj[16] = {0};
  strncpy(mesaj, komut, sizeof(mesaj) - 1);

  esp_err_t sonuc = esp_now_send(
    hedef,
    (uint8_t *)mesaj,
    sizeof(mesaj)
  );

  if (sonuc != ESP_OK) {
    Serial.println("Gonderme hatasi!");
  }
}

void setup() {
  Serial.begin(115200);

  Wire.begin(21, 22);
  Wire.setClock(100000);
  delay(500);

  // Sensoru uyandir
  Wire.beginTransmission(MPU);
  Wire.write(0x6B);
  Wire.write(0x00);

  if (Wire.endTransmission() != 0) {
    Serial.println("Sensor hatasi!");
    return;
  }

  // ESP-NOW ayarlari
  WiFi.mode(WIFI_STA);
  WiFi.disconnect();

  if (esp_wifi_set_channel(
      1, WIFI_SECOND_CHAN_NONE) != ESP_OK) {
    Serial.println("Kanal hatasi!");
    return;
  }

  if (esp_now_init() != ESP_OK) {
    Serial.println("ESP-NOW hatasi!");
    return;
  }

  esp_now_peer_info_t peer = {};
  memcpy(peer.peer_addr, hedef, 6);
  peer.channel = 1;
  peer.ifidx = WIFI_IF_STA;
  peer.encrypt = false;

  if (esp_now_add_peer(&peer) != ESP_OK) {
    Serial.println("Peer ekleme hatasi!");
    return;
  }

  // Baslangic kalibrasyonu
  Serial.println("Eldiveni normal konumda tut!");
  delay(2000);

  float toplamPitch = 0;
  float toplamRoll = 0;
  float p, r;
  int sayac = 0;

  for (int i = 0; i < 50; i++) {
    if (aciOku(p, r)) {
      toplamPitch += p;
      toplamRoll += r;
      sayac++;
    }
    delay(20);
  }

  if (sayac < 40) {
    Serial.println("Kalibrasyon hatasi!");
    return;
  }

  pitchZero = toplamPitch / sayac;
  rollZero = toplamRoll / sayac;

  hazir = true;
  Serial.println("GONDERICI HAZIR!");
}

void loop() {
  if (!hazir) {
    delay(1000);
    return;
  }

  float pitch, roll;
  const char *komut = "STOP";

  if (aciOku(pitch, roll)) {
    pitch -= pitchZero;
    roll -= rollZero;

    if (tersRoll)
      roll = -roll;

    float absPitch = fabs(pitch);
    float absRoll = fabs(roll);

    // Her iki aci merkezdeyse STOP
    if (absPitch <= 25 && absRoll <= 25) {
      komut = "STOP";
    }

    // Acilar 100 dereceyi asarsa STOP
    else if (absPitch > 100 || absRoll > 100) {
      komut = "STOP";
    }

    // Pitch daha baskinsa ileri/geri
    else if (absPitch >= absRoll) {
      if (pitch > 25)
        komut = "FORWARD";
      else if (pitch < -25)
        komut = "BACKWARD";
    }

    // Roll daha baskinsa sag/sol
    else {
      if (roll > 25)
        komut = "RIGHT";
      else if (roll < -25)
        komut = "LEFT";
    }

    Serial.print("Pitch: ");
    Serial.print(pitch, 2);

    Serial.print(" | Roll: ");
    Serial.print(roll, 2);

    Serial.print(" | Komut: ");
    Serial.println(komut);
  }
  else {
    Serial.println("Sensor hatasi -> STOP");
  }

  // Her 50 ms'de kablosuz gonder
  komutGonder(komut);
  delay(50);
}
