/*
  NOVA Care - ESP32-S3 N16R8 prototype (fixed version)
  Libraries (Arduino Library Manager):
    - SparkFun MAX3010x Pulse and Proximity Sensor Library
    - ArduinoJson (v7)
  Test only with a dummy dispenser. Not a medical device.
*/
#include <WiFi.h>
#include <WebServer.h>
#include <Preferences.h>
#include <Wire.h>
#include <ArduinoJson.h>
#include <esp_timer.h>
#include "MAX30105.h"
#include "heartRate.h"

const char* WIFI_SSID = "YOUR_WIFI_NAME";
const char* WIFI_PASS = "YOUR_WIFI_PASSWORD";

// Change pins to match your wiring. ESP32-S3 GPIO numbers:
static const int I2C_SDA = 8;
static const int I2C_SCL = 9;
static const int RELAY_PIN = 10;
static const int DROP_SENSOR_PIN = 11; // momentary digital pulse, active LOW
static const bool RELAY_ACTIVE_HIGH = true;
static const uint32_t MISSED_DOSE_WINDOW_SEC = 1800; // doses older than this are skipped, never dispensed late

WebServer server(80);
Preferences prefs;
MAX30105 particleSensor;

bool sensorFound = false, wearing = false, motorOn = false, timeValid = false;
volatile bool dropFlag = false;
uint32_t motorStarted = 0;
uint32_t lastBeat = 0;
float bpm = 0;
int bpmAvg = 0;
long irValue = 0;
uint32_t epochAtSync = 0;
int64_t secAtSync = 0;
int32_t tzOffsetSec = 0;
String lastEvent = "No event yet";
String medName = "Medicine";
String medTime = "08:00";
int intervalMin = 480;
int maxRunSec = 5;
uint32_t nextDoseEpoch = 0;

int64_t uptimeSec() { return esp_timer_get_time() / 1000000LL; } // no 49-day millis() overflow

void IRAM_ATTR onDrop() { dropFlag = true; }

void setRelay(bool on) {
  motorOn = on;
  digitalWrite(RELAY_PIN, (on == RELAY_ACTIVE_HIGH) ? HIGH : LOW);
}
uint64_t nowEpoch() {
  if (!timeValid) return 0;
  return (uint64_t)epochAtSync + (uint64_t)(uptimeSec() - secAtSync);
}
String clockText(uint64_t e) {
  if (!e) return "time-not-set";
  time_t t = (time_t)((int64_t)e + tzOffsetSec);
  struct tm tmv; gmtime_r(&t, &tmv);
  char b[24]; strftime(b, sizeof(b), "%Y-%m-%d %H:%M:%S", &tmv);
  return String(b);
}
void eventLog(const String& s) {
  lastEvent = clockText(nowEpoch()) + " | " + s;
  prefs.putString("lastEvent", lastEvent);
  Serial.println(lastEvent);
}
bool parseHHMM(const String& t, int& hh, int& mm) {
  if (t.length() != 5 || t.charAt(2) != ':') return false;
  if (!isDigit(t.charAt(0)) || !isDigit(t.charAt(1)) || !isDigit(t.charAt(3)) || !isDigit(t.charAt(4))) return false;
  hh = t.substring(0, 2).toInt(); mm = t.substring(3, 5).toInt();
  return hh >= 0 && hh < 24 && mm >= 0 && mm < 60;
}
// Next occurrence of HH:mm in the phone's local time zone, strictly after "now".
uint32_t nextDailyEpoch(uint64_t now, const String& t) {
  int hh = 8, mm = 0; parseHHMM(t, hh, mm);
  int64_t local = (int64_t)now + tzOffsetSec;
  int64_t secOfDay = ((local % 86400) + 86400) % 86400;
  int64_t cand = (int64_t)now - secOfDay + hh * 3600 + mm * 60;
  if (cand <= (int64_t)now) cand += 86400;
  return (uint32_t)cand;
}
void stopMotor(const String& why) {
  if (motorOn) { setRelay(false); eventLog(why); }
}
void startMotor() {
  if (motorOn) return;
  dropFlag = false;
  setRelay(true); motorStarted = millis();
  eventLog("Dose mechanism started: " + medName);
}
void handleDrop() {
  if (!dropFlag) return;
  dropFlag = false;
  if (motorOn) stopMotor("Drop sensor pulse received; motor stopped");
}
void checkMotorTimeout() {
  if (motorOn && millis() - motorStarted >= (uint32_t)maxRunSec * 1000UL) {
    stopMotor("TIMEOUT: no drop confirmation; inspect dispenser");
  }
}
void updateHeart() {
  if (!sensorFound) return;
  irValue = particleSensor.getIR();
  // Approximate contact detection only; tune threshold for the actual sensor enclosure.
  bool contact = irValue > 50000;
  if (!contact) { bpm = 0; bpmAvg = 0; return; }
  if (checkForBeat(irValue)) {
    uint32_t delta = millis() - lastBeat; lastBeat = millis();
    if (delta == 0) return;
    float candidate = 60.0 / (delta / 1000.0);
    if (candidate > 35 && candidate < 210) {
      bpm = candidate;
      static int samples[4] = {0, 0, 0, 0}; static uint8_t idx = 0;
      samples[idx] = (int)candidate; idx = (idx + 1) % 4;
      int sum = 0, n = 0; for (int v : samples) if (v > 0) { sum += v; n++; }
      bpmAvg = n ? sum / n : 0;
    }
  }
}
void handleStatus() {
  JsonDocument d;
  bool ap = (WiFi.getMode() & WIFI_AP) && WiFi.status() != WL_CONNECTED;
  d["ip"] = ap ? WiFi.softAPIP().toString() : WiFi.localIP().toString();
  d["timeValid"] = timeValid;
  d["epoch"] = (uint32_t)nowEpoch();
  d["bpm"] = wearing ? bpmAvg : 0;
  d["wearing"] = wearing;
  d["wearState"] = wearing ? "selected-on-wrist" : "removed/not-selected";
  d["signal"] = sensorFound ? (irValue > 50000 ? "contact-signal" : "weak/no-contact") : "MAX30102-not-found";
  d["motorOn"] = motorOn;
  d["lastEvent"] = lastEvent;
  d["sensorFound"] = sensorFound;
  d["medName"] = medName;
  d["medTime"] = medTime;
  d["intervalMin"] = intervalMin;
  d["maxRunSec"] = maxRunSec;
  d["nextDoseEpoch"] = nextDoseEpoch;
  String out; serializeJson(d, out); server.send(200, "application/json", out);
}
void handleWear() {
  JsonDocument d;
  if (deserializeJson(d, server.arg("plain"))) { server.send(400, "text/plain", "bad json"); return; }
  wearing = d["wearing"] | false;
  eventLog(wearing ? "Wear monitoring selected; wait for stable signal" : "Sensor removed/monitoring paused; no pulse alerts");
  server.send(200, "application/json", "{\"ok\":true}");
}
void handleTime() {
  JsonDocument d;
  if (deserializeJson(d, server.arg("plain"))) { server.send(400, "text/plain", "bad json"); return; }
  uint64_t e = d["epoch"] | 0ULL;
  if (e < 1700000000ULL) { server.send(400, "text/plain", "invalid epoch"); return; }
  // Optional: phone's UTC offset in seconds (e.g. Iran = 12600). Without it, HH:mm is treated as UTC.
  int tz = d["tzOffsetSec"] | 0;
  if (tz < -50400 || tz > 50400) { server.send(400, "text/plain", "invalid tz"); return; }
  tzOffsetSec = tz; prefs.putInt("tz", tzOffsetSec);
  epochAtSync = (uint32_t)e; secAtSync = uptimeSec(); timeValid = true;
  // Keep a still-valid saved schedule; otherwise take the next HH:mm.
  if (nextDoseEpoch <= e) {
    nextDoseEpoch = nextDailyEpoch(e, medTime);
    prefs.putUInt("nextDose", nextDoseEpoch);
  }
  eventLog("Phone clock synchronized");
  server.send(200, "application/json", "{\"ok\":true}");
}
void handleMedication() {
  JsonDocument d;
  if (deserializeJson(d, server.arg("plain"))) { server.send(400, "text/plain", "bad json"); return; }
  String n = d["name"] | "Medicine", t = d["time"] | "08:00";
  int im = d["intervalMin"] | 0, mr = d["maxRunSec"] | 5;
  int hh, mm;
  if (n.length() == 0 || n.length() > 60 || !parseHHMM(t, hh, mm) || im < 0 || im > 10080 || mr < 1 || mr > 30) {
    server.send(400, "application/json", "{\"ok\":false,\"error\":\"invalid values\"}"); return;
  }
  medName = n; medTime = t; intervalMin = im; maxRunSec = mr;
  prefs.putString("medName", medName); prefs.putString("medTime", medTime);
  prefs.putInt("intervalMin", intervalMin); prefs.putInt("maxRunSec", maxRunSec);
  if (timeValid) {
    nextDoseEpoch = nextDailyEpoch(nowEpoch(), t);
    prefs.putUInt("nextDose", nextDoseEpoch);
  }
  eventLog("Medication schedule saved: " + medName + " at " + medTime);
  server.send(200, "application/json", "{\"ok\":true}");
}
void checkSchedule() {
  if (!timeValid || motorOn || nextDoseEpoch == 0) return;
  uint64_t now = nowEpoch();
  if (now < nextDoseEpoch) return;
  if (now - nextDoseEpoch <= MISSED_DOSE_WINDOW_SEC) startMotor();
  else eventLog("Missed dose skipped (too late): " + medName);
  // Advance past 'now' so a missed schedule can never fire repeatedly.
  if (intervalMin > 0) {
    uint32_t step = (uint32_t)intervalMin * 60UL;
    while (nextDoseEpoch <= now) nextDoseEpoch += step;
  } else nextDoseEpoch = 0;
  prefs.putUInt("nextDose", nextDoseEpoch);
}
void setup() {
  Serial.begin(115200);
  // Set the safe level BEFORE enabling the output so an active-low relay never glitches on boot.
  digitalWrite(RELAY_PIN, RELAY_ACTIVE_HIGH ? LOW : HIGH);
  pinMode(RELAY_PIN, OUTPUT); setRelay(false);
  pinMode(DROP_SENSOR_PIN, INPUT_PULLUP);
  attachInterrupt(digitalPinToInterrupt(DROP_SENSOR_PIN), onDrop, FALLING);
  Wire.begin(I2C_SDA, I2C_SCL);
  sensorFound = particleSensor.begin(Wire, I2C_SPEED_FAST);
  if (sensorFound) {
    particleSensor.setup();
    particleSensor.setPulseAmplitudeRed(0x0A);
    particleSensor.setPulseAmplitudeGreen(0);
  }
  prefs.begin("nova-care", false);
  medName = prefs.getString("medName", "Medicine");
  medTime = prefs.getString("medTime", "08:00");
  intervalMin = prefs.getInt("intervalMin", 480);
  maxRunSec = prefs.getInt("maxRunSec", 5);
  lastEvent = prefs.getString("lastEvent", "No event yet");
  nextDoseEpoch = prefs.getUInt("nextDose", 0);
  tzOffsetSec = prefs.getInt("tz", 0);
  WiFi.mode(WIFI_STA); WiFi.setAutoReconnect(true); WiFi.begin(WIFI_SSID, WIFI_PASS);
  Serial.print("Connecting Wi-Fi");
  uint32_t start = millis();
  while (WiFi.status() != WL_CONNECTED && millis() - start < 15000) { delay(300); Serial.print("."); }
  if (WiFi.status() == WL_CONNECTED) Serial.println("\nIP: " + WiFi.localIP().toString());
  else {
    WiFi.mode(WIFI_AP);
    WiFi.softAP("NOVA-Care", "nova-care-123");
    Serial.println("\nAP IP: " + WiFi.softAPIP().toString());
  }
  server.on("/status", HTTP_GET, handleStatus);
  server.on("/wear", HTTP_POST, handleWear);
  server.on("/time", HTTP_POST, handleTime);
  server.on("/medication", HTTP_POST, handleMedication);
  server.onNotFound([]() { server.send(404, "text/plain", "not found"); });
  server.begin();
  Serial.println("NOVA Care HTTP server ready. Sync time from phone after every reboot.");
}
void loop() {
  server.handleClient();
  updateHeart();
  handleDrop();
  checkMotorTimeout();
  checkSchedule();
  delay(5);
}
