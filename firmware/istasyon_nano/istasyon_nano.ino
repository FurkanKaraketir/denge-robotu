// Denge Robotu v2 - dock firmware (Arduino Nano, ATmega328P).
//
//  D3  -> 100 ohm -> IR LED 940 nm -> GND   38 kHz beacon (Timer2 OC2B), coded frames, see below
//  D5  -> 330 ohm -> IR ON LED -> GND      lit while the beacon runs
//  D2  <- 2 micro switches (NO) in series to GND, INPUT_PULLUP: LOW = robot sitting square on the dock
//  D4  -> relay IN                          relay closes the charger output onto the spring pins
//
// Relay rule (README > Wiring): close when D2 has read LOW for 0.5 s, open at once when it goes HIGH.
// The charging LEDs are driven by the charge module itself, not by this code (spec 4.3).
//
// Beacon frame (must match the robot's hw.cpp decoder):
//   header mark 2400 us, then 8 bits MSB first, each = space 600 us + mark 600 us (0) / 1200 us (1),
//   then a gap. Value BEACON_ID. The VS1838B needs bursts with gaps, a steady carrier is ignored.
//
// Board: "Arduino Nano" (ATmega328P; choose "Old Bootloader" if upload fails). No extra libraries.
// Do not use tone() or analogWrite() on pins 3 and 11: Timer2 makes the carrier.

const uint8_t PIN_SW = 2;
const uint8_t PIN_IR = 3;           // OC2B, fixed by the hardware timer
const uint8_t PIN_RELAY = 4;
const uint8_t PIN_IR_LED = 5;

const bool RELAY_ACTIVE_LOW = true; // most blue 1-channel modules switch on with IN = LOW: check yours
const uint16_t DOCK_CONFIRM_MS = 500;
const uint8_t BEACON_ID = 0xA5;
const uint8_t FRAME_GAP_MS = 16;    // ~30 ms frame period

const uint16_t HDR_MARK = 2400, BIT_SPACE = 600, ZERO_MARK = 600, ONE_MARK = 1200;

static bool relayOn = false;
static uint32_t pressedSince = 0;
static uint8_t releasedCount = 0;

static inline void carrierOn() { TCCR2A |= _BV(COM2B1); }
static inline void carrierOff() {
  TCCR2A &= ~_BV(COM2B1);
  PORTD &= ~_BV(PD3);               // LED off between bursts
}

static void carrierInit() {
  pinMode(PIN_IR, OUTPUT);
  digitalWrite(PIN_IR, LOW);
  // Timer2 phase-correct PWM, TOP = OCR2A (mode 5), no prescaler: f = 16 MHz / (2 * 210) = 38.1 kHz
  TCCR2A = _BV(WGM20);
  TCCR2B = _BV(WGM22) | _BV(CS20);
  OCR2A = 210;
  OCR2B = 70;                       // ~33 % duty
  carrierOff();
}

static void setRelay(bool on) {
  relayOn = on;
  digitalWrite(PIN_RELAY, (on ^ RELAY_ACTIVE_LOW) ? HIGH : LOW);
  Serial.println(on ? F("robot docked: relay ON, pins live") : F("robot gone: relay OFF, pins dead"));
}

// called often (at least every few ms) so the relay opens as soon as the robot leaves
static void pollSwitches() {
  bool pressed = digitalRead(PIN_SW) == LOW;
  uint32_t now = millis();
  if (pressed) {
    releasedCount = 0;
    if (!pressedSince) pressedSince = now | 1;
    if (!relayOn && now - pressedSince >= DOCK_CONFIRM_MS) setRelay(true);
  } else {
    pressedSince = 0;
    if (relayOn && ++releasedCount >= 2) setRelay(false);   // 2 reads ~1 ms apart: ignore a single spike
  }
}

static void mark(uint16_t us) { carrierOn(); delayMicroseconds(us); carrierOff(); }

static void sendFrame(uint8_t value) {
  mark(HDR_MARK);
  for (int8_t b = 7; b >= 0; b--) {
    delayMicroseconds(BIT_SPACE);
    mark((value >> b) & 1 ? ONE_MARK : ZERO_MARK);
  }
}

void setup() {
  digitalWrite(PIN_RELAY, RELAY_ACTIVE_LOW ? HIGH : LOW);   // relay off before the pin becomes an output
  pinMode(PIN_RELAY, OUTPUT);
  pinMode(PIN_SW, INPUT_PULLUP);
  pinMode(PIN_IR_LED, OUTPUT);
  Serial.begin(115200);
  carrierInit();
  digitalWrite(PIN_IR_LED, HIGH);
  Serial.println(F("Denge Robotu v2 dock: IR beacon on, waiting for the robot"));
}

void loop() {
  pollSwitches();
  sendFrame(BEACON_ID);             // ~15 ms
  uint32_t t0 = millis();
  while (millis() - t0 < FRAME_GAP_MS) {
    pollSwitches();
    delay(1);
  }
}
