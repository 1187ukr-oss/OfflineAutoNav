// OfflineAutoNav — USB-гіроскоп на ESP32 (або ESP32-S3/C3 з USB) + MPU6050 / MPU9250 і опційно BMP280.
// Підключення I2C: SDA=GPIO21, SCL=GPIO22 (ESP32) — змініть PIN_SDA/PIN_SCL під свою плату.
// Вихід по USB-серійному порту 115200 бод, ~50 Гц:
//   IMU,gx,gy,gz,ax,ay,az   (рад/с, м/с²)
//   BARO,hPa                (раз на секунду, якщо є BMP280)
// Додаток визначає пристрій автоматично за префіксом "IMU," (UsbDeviceHub.kt).
// Плата повинна бути з CDC-ACM (ESP32-S3/C3 native USB) або з мостом CH340/CP210x у режимі CDC.

#include <Wire.h>

#define PIN_SDA 21
#define PIN_SCL 22
#define MPU_ADDR 0x68
#define BMP_ADDR 0x76

static const float GYRO_SCALE = (500.0f / 32768.0f) * (PI / 180.0f);  // ±500 °/с
static const float ACC_SCALE = (4.0f / 32768.0f) * 9.80665f;           // ±4 g

bool hasBmp = false;
uint16_t digT1, digP1;
int16_t digT2, digT3, digP2, digP3, digP4, digP5, digP6, digP7, digP8, digP9;
int32_t tFine;

void writeReg(uint8_t addr, uint8_t reg, uint8_t val) {
  Wire.beginTransmission(addr);
  Wire.write(reg);
  Wire.write(val);
  Wire.endTransmission();
}

bool readRegs(uint8_t addr, uint8_t reg, uint8_t* buf, uint8_t n) {
  Wire.beginTransmission(addr);
  Wire.write(reg);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom((int)addr, (int)n) != n) return false;
  for (uint8_t i = 0; i < n; i++) buf[i] = Wire.read();
  return true;
}

void initMpu() {
  writeReg(MPU_ADDR, 0x6B, 0x01);  // вихід зі сну, тактування від гіроскопа
  writeReg(MPU_ADDR, 0x1A, 0x03);  // DLPF ~44 Гц
  writeReg(MPU_ADDR, 0x19, 0x04);  // 200 Гц
  writeReg(MPU_ADDR, 0x1B, 0x08);  // ±500 °/с
  writeReg(MPU_ADDR, 0x1C, 0x08);  // ±4 g
}

void initBmp() {
  uint8_t id;
  if (!readRegs(BMP_ADDR, 0xD0, &id, 1) || (id != 0x58 && id != 0x60)) return;
  uint8_t c[24];
  if (!readRegs(BMP_ADDR, 0x88, c, 24)) return;
  digT1 = c[1] << 8 | c[0]; digT2 = c[3] << 8 | c[2]; digT3 = c[5] << 8 | c[4];
  digP1 = c[7] << 8 | c[6]; digP2 = c[9] << 8 | c[8]; digP3 = c[11] << 8 | c[10];
  digP4 = c[13] << 8 | c[12]; digP5 = c[15] << 8 | c[14]; digP6 = c[17] << 8 | c[16];
  digP7 = c[19] << 8 | c[18]; digP8 = c[21] << 8 | c[20]; digP9 = c[23] << 8 | c[22];
  writeReg(BMP_ADDR, 0xF5, 0x10);  // фільтр x16
  writeReg(BMP_ADDR, 0xF4, 0x57);  // T x2, P x16, normal mode
  hasBmp = true;
}

float readPressureHpa() {
  uint8_t d[6];
  if (!readRegs(BMP_ADDR, 0xF7, d, 6)) return NAN;
  int32_t adcP = ((int32_t)d[0] << 12) | ((int32_t)d[1] << 4) | (d[2] >> 4);
  int32_t adcT = ((int32_t)d[3] << 12) | ((int32_t)d[4] << 4) | (d[5] >> 4);
  int32_t v1 = ((((adcT >> 3) - ((int32_t)digT1 << 1))) * ((int32_t)digT2)) >> 11;
  int32_t v2 = (((((adcT >> 4) - ((int32_t)digT1)) * ((adcT >> 4) - ((int32_t)digT1))) >> 12) * ((int32_t)digT3)) >> 14;
  tFine = v1 + v2;
  int64_t p1 = ((int64_t)tFine) - 128000;
  int64_t p2 = p1 * p1 * (int64_t)digP6;
  p2 = p2 + ((p1 * (int64_t)digP5) << 17);
  p2 = p2 + (((int64_t)digP4) << 35);
  p1 = ((p1 * p1 * (int64_t)digP3) >> 8) + ((p1 * (int64_t)digP2) << 12);
  p1 = (((((int64_t)1) << 47) + p1)) * ((int64_t)digP1) >> 33;
  if (p1 == 0) return NAN;
  int64_t p = 1048576 - adcP;
  p = (((p << 31) - p2) * 3125) / p1;
  p1 = (((int64_t)digP9) * (p >> 13) * (p >> 13)) >> 25;
  p2 = (((int64_t)digP8) * p) >> 19;
  p = ((p + p1 + p2) >> 8) + (((int64_t)digP7) << 4);
  return (float)p / 25600.0f;
}

void setup() {
  Serial.begin(115200);
  Wire.begin(PIN_SDA, PIN_SCL, 400000);
  delay(100);
  initMpu();
  initBmp();
}

uint32_t lastImu = 0, lastBaro = 0;

void loop() {
  uint32_t now = millis();
  if (now - lastImu >= 20) {
    lastImu = now;
    uint8_t b[14];
    if (readRegs(MPU_ADDR, 0x3B, b, 14)) {
      int16_t ax = b[0] << 8 | b[1], ay = b[2] << 8 | b[3], az = b[4] << 8 | b[5];
      int16_t gx = b[8] << 8 | b[9], gy = b[10] << 8 | b[11], gz = b[12] << 8 | b[13];
      Serial.printf("IMU,%.5f,%.5f,%.5f,%.4f,%.4f,%.4f\n",
                    gx * GYRO_SCALE, gy * GYRO_SCALE, gz * GYRO_SCALE,
                    ax * ACC_SCALE, ay * ACC_SCALE, az * ACC_SCALE);
    } else {
      initMpu();  // повторна ініціалізація після збою шини
    }
  }
  if (hasBmp && now - lastBaro >= 1000) {
    lastBaro = now;
    float hpa = readPressureHpa();
    if (!isnan(hpa)) Serial.printf("BARO,%.2f\n", hpa);
  }
}
