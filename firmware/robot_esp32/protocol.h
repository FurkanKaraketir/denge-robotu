// Denge Robotu v2 - the one command format, shared by every link: glove (ESP-NOW), phone app (UDP),
// web page and serial. Keep the copy in firmware/eldiven_test identical.
//
// A motion command is one upper-case ASCII word: FORWARD, BACKWARD, LEFT, RIGHT, STOP.
// Over ESP-NOW the glove (firmware/eldiven) sends it as a CMD_MSG_LEN-byte, zero-padded char array,
// broadcast on Wi-Fi channel WIFI_CHANNEL (config.h), every 50 ms: the hand's current gesture, STOP when
// the hand is level. The robot acts when the gesture changes (README.html > Glove link).
// The app, web page and serial send the same words as text (any case is accepted).
#pragma once
#include <stdint.h>
#include <string.h>
#include <strings.h>

#define CMD_MSG_LEN 16

enum CmdWord : int8_t { WORD_NONE = -1, WORD_STOP, WORD_FORWARD, WORD_BACKWARD, WORD_LEFT, WORD_RIGHT };

static const char *const CMD_WORDS[] = {"STOP", "FORWARD", "BACKWARD", "LEFT", "RIGHT"};

// the word in a message (zero-padded or not, trailing spaces / CR / LF ignored), WORD_NONE if it is none of them
static inline CmdWord cmdWordFromMsg(const uint8_t *data, int len) {
  if (len <= 0 || len > CMD_MSG_LEN) return WORD_NONE;
  char s[CMD_MSG_LEN + 1];
  memcpy(s, data, len);
  s[len] = 0;
  for (int i = strlen(s) - 1; i >= 0 && (s[i] == ' ' || s[i] == '\r' || s[i] == '\n'); i--) s[i] = 0;
  for (int i = 0; i < (int)(sizeof(CMD_WORDS) / sizeof(CMD_WORDS[0])); i++)
    if (!strcasecmp(s, CMD_WORDS[i])) return (CmdWord)i;
  return WORD_NONE;
}

// fills msg with the word, zero-padded, ready for esp_now_send(.., msg, CMD_MSG_LEN)
static inline void makeCmdMsg(char msg[CMD_MSG_LEN], CmdWord w) {
  memset(msg, 0, CMD_MSG_LEN);
  if (w != WORD_NONE) strncpy(msg, CMD_WORDS[w], CMD_MSG_LEN - 1);
}
