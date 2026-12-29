# LGMagicRemote — LG Magic Remote Pointer for Android TV

แอป Android TV และ Native Root Daemon สำหรับใช้งาน **LG Magic Remote (MR19–MR25+ โดยเฉพาะ LGE MR22N)** เป็น **Air Mouse เคอร์เซอร์เมาส์ทั้งระบบ**, ล้อเลื่อน (Scroll Wheel) และปุ่มควบคุมครบชุดบนกล่อง Android TV (ทดสอบกับ **X96 M200 — Android 14, `armeabi-v7a`**)

## ฟีเจอร์หลัก
- **รองรับ LGE MR22N เต็มรูปแบบ:**
  - แก้ไขเมทริกซ์ Gyro/Accel ใน SCD 260 ไบต์ที่หมุนรอบแกน Z อยู่ +90° (`R(-90°)`) อัตโนมัติ ทำให้แกน Pitch/Roll/Yaw ทำงานถูกต้อง (และยังคงรองรับ MR20 เดิม)
  - รองรับการประกอบข้อมูล SCD `0xF9 0x17` แบบ 2-chunk ผ่าน Input Report
- **เคอร์เซอร์ลื่นไหลใกล้เคียง webOS:**
  - **One-Euro Filter (Adaptive Low-Pass)** สำหรับแกน X/Y (`min_cutoff = 1.8`, `beta = 0.06`, `d_cutoff = 1.0`, ใช้ `dt` จาก SCD)
  - **Smoothstep Deadzone** ช่วง `0.7–2.0 deg/s` (default `0.7 deg/s`) ลดอาการหนืด/กระโดดเวลาเล็งช้าๆ
  - **Soft Precision / Acceleration Curve** (`0.70–1.35x`) พร้อม Gravity Roll Compensation, Sub-pixel Accumulator และ Click Damping (`0.45x`)
  - ค่าเริ่มต้น `sensitivityX = 1400`, `sensitivityY = 1400` ตรงกันทั้งฝั่ง C daemon และแอป Android
- **Virtual Mouse + Keyboard ทั้งระบบผ่าน `/dev/uinput`** รองรับทั้ง `armeabi-v7a` และ `arm64-v8a`

## โครงสร้างโปรเจกต์
```text
LGMagicRemote/
├── app/src/main/cpp/               # Native Root Daemon (C11)
│   ├── lg_protocol.[ch]            # แปลง 0xFD, ประกอบ/แปลง SCD, แก้แกน MR22N +90°
│   ├── airmouse.[ch]               # One-Euro filter, smoothstep deadzone, accel, roll compensation
│   ├── hidraw_scanner.[ch]         # สแกนหา /dev/hidraw* และส่งคำสั่ง 0xF9 แบบ async
│   ├── uinput_device.[ch]          # สร้าง virtual mouse & keyboard ผ่าน /dev/uinput
│   └── main.c                      # poll loop, chunked SCD, JSON IPC (127.0.0.1:47921)
├── app/src/main/java/com/lgmagic/pointer/  # Kotlin Android TV App & Foreground Service
└── native_tests/
    └── test_airmouse.c             # Native C unit tests (รวมเคส MR22N +90° และ One-Euro)
```

## การทดสอบและ Build (สำหรับนักพัฒนา)

### 1. รัน Native C Unit Tests
```bash
gcc -Wall -Wextra -Werror -std=c11 -O2 \
  native_tests/test_airmouse.c \
  app/src/main/cpp/lg_protocol.c \
  app/src/main/cpp/airmouse.c \
  -lm -o /tmp/test_airmouse && /tmp/test_airmouse
```

### 2. Build APK (รองรับ `armeabi-v7a` และ `arm64-v8a`)
ต้องมี Android SDK + NDK (เช่น NDK `28.2.13676358`) กำหนดไว้ใน `local.properties`:
```properties
sdk.dir=/path/to/android-sdk
ndk.dir=/path/to/android-sdk/ndk/28.2.13676358
```
จากนั้นรัน:
```bash
gradle assembleDebug --no-daemon --max-workers=2
```
ไฟล์ APK จะอยู่ที่ `app/build/outputs/apk/debug/app-debug.apk` (สคริปต์จะตรวจจับโฟลเดอร์ NDK LLVM prebuilt ตาม OS อัตโนมัติ รองรับทั้ง Linux, macOS และ Windows `.cmd`)

## การติดตั้งและใช้งานกับ LGE MR22N บน Android TV (X96 M200)
1. **ติดตั้ง APK:**
   ```bash
   adb connect <IP_กล่อง>:5555
   adb -s <IP_กล่อง>:5555 install -r app/build/outputs/apk/debug/app-debug.apk
   ```
2. **จับคู่รีโมท Bluetooth:**
   - กด **Home + Back** บนรีโมทค้าง 5 วินาทีเพื่อล้างการจับคู่เดิม (ถ้าเคยต่อกับทีวี LG)
   - เปิด **ตั้งค่า Bluetooth** บนกล่อง → เลือก **Pair new device**
   - กดปุ่ม **ล้อเลื่อน (OK)** บนรีโมท 1 ครั้ง → เลือก `LGE MR22N`
   - *สำคัญเมื่อใช้ร่วมกับทีวี LG webOS:* ให้บังหัว IR ด้านหน้ารีโมท (หรือหันรีโมทหนีจากทีวี) ระหว่างจับคู่หรือปลุกรีโมท ไม่เช่นนั้นทีวี LG จะรับสัญญาณ IR แล้ว Auto-Register แย่งรีโมทไปจับคู่แทน (สามารถใช้เทปดำเล็กๆ ปิดหัว IR ของรีโมทได้)
3. **เริ่มใช้งาน:**
   - เปิดแอป **LG Magic Pointer** และอนุญาตสิทธิ์ Root (`su` / Magisk) หรือรัน daemon ผ่าน `adb root`
   - เมื่อบูตเครื่อง ระบบจะปิด Android 14 BLE Local Privacy (`bluetooth.core.gap.le.privacy.enabled=false`) อัตโนมัติเพื่อให้ `LGE MR22N` ต่อกลับเข้า Public MAC เดิมของกล่องได้เสมอ และจะสแกน `/dev/hidraw*` อัตโนมัติ (`auto`)
   - เขย่ารีโมทเพื่อเปิดเคอร์เซอร์, กดล้อเลื่อน (OK) เพื่อคลิกซ้าย, หมุนล้อเพื่อ scroll, กด D-Pad เพื่อสลับกลับโหมดปุ่มกด

## การตรวจสอบปัญหาผ่าน ADB
```bash
# ดู log ของ daemon
adb -s <IP_กล่อง>:5555 shell 'cat /data/local/tmp/lg_magic.log'

# เช็กสถานะสดจาก IPC
adb -s <IP_กล่อง>:5555 shell '(echo "CMD status"; sleep 0.3) | toybox nc 127.0.0.1 47921'

# เช็กว่าปิด BLE Local Privacy แล้ว
adb -s <IP_กล่อง>:5555 shell 'getprop bluetooth.core.gap.le.privacy.enabled'
```
