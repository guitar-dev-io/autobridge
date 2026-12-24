# Wayondroid × DuoScreen: ผลการตรวจสอบและ POC

ตรวจกับ AutoBridge `1dd6e69` และ Wayondroid [`99f64b1`](https://github.com/yoro1836/wayondroid/tree/99f64b19a62500f03ee3b82175fe06ebcf54299c)

**สรุป: ยังไม่ integrate** Guest ของ Wayondroid ต้องมี child process 60 ตัวขึ้นไป แต่ Android 12+
ยอมให้มีรวมกันทั้งเครื่อง 32 ตัว การปลดเพดานนี้ต้องใช้ ADB หรือ Developer options ซึ่งขัดกับเป้าหมายหลัก
จึงไม่มี backend, feature flag หรือปุ่มใหม่ในแอป มีเพียงแอปทดสอบแยกในโฟลเดอร์นี้

## วิธีใช้แอปทดสอบ

แอปนี้ไม่มีโค้ดของ Wayondroid ไม่ขอ permission และไม่เข้า build ปกติ มันเปิด process `sleep` 64 ตัว
แล้วนับว่า Android ปล่อยให้อยู่กี่ตัว ใช้เวลาไม่เกิน 11 นาที

```bash
./gradlew -PwayondroidPoc=true :wayondroidpoc:assembleDebug
```

1. คัดลอก `poc/wayondroid/build/outputs/apk/debug/wayondroidpoc-debug.apk` ไปที่มือถือแล้วติดตั้งจากแอปไฟล์ (ไม่ต้องใช้ ADB)
2. ปิด Developer options, USB debugging และ Shizuku แล้วรีสตาร์ตเครื่อง
3. เปิดแอป กด "เริ่มทดสอบ" แล้วเปิดหน้าจอค้างไว้จนแอปหยุดเอง

| ผล | ความหมาย |
|---|---|
| `BLOCKED` | เครื่องนี้รัน guest ไม่ได้ตามเงื่อนไข มีเหตุผลบอกใต้ผล |
| `INVALID_TEST` | Developer options หรือ USB debugging ยังเปิดอยู่ หรืออ่านค่าไม่ได้ |
| `NOT_PROVEN` | ยังไม่ได้ทดสอบ หรือยังรันไม่ครบ |
| `PROCESS_LIMIT_CLEARED` | ผ่านเฉพาะเรื่องจำนวน process ยังต้องลอง boot guest จริง |

## 1. โครงสร้างเดิมของ AutoBridge

| ส่วน | ที่อยู่ | ใช้ซ้ำได้หรือไม่ |
|---|---|---|
| Layout, preset, ลากเส้นแบ่ง | `duoscreen/layout` | ได้ เป็นโค้ดคำนวณล้วน |
| Compositor (GL, หนึ่ง `Surface` ต่อ pane) | `duoscreen/render/DuoScreenCompositor.kt` | ได้ `addPaneBlocking()` คืน `Surface` ที่ใครวาดลงก็ได้ |
| แยก touch ตาม pane, scroll, pinch | `duoscreen/input` | ได้ แต่ปลายทางเป็น `MotionEvent` ต่อ display ต้องมีตัวแปลง |
| Session และการต่อรถใหม่ | `DuoScreenHost.kt` | ได้ |
| Backend: Shizuku, Root, ADB | `duoscreen/system` | คงเดิม ค่าเริ่มต้นคือ Shizuku |
| Build flavor | `:duoscreen` อยู่ใน `personal`/`lab` เท่านั้น | คงเดิม |

`DuoScreenPrivilegedOps` ออกแบบมาเพื่อเปิดแอปของเครื่องลง display ถ้าจะเพิ่ม guest ในอนาคต
ควรเพิ่มเป็น "ชนิดของเนื้อหาใน pane" ไม่ใช่ค่าใหม่ใน `DuoScreenBackend` เพราะ guest ไม่มี display ของเครื่องและเปิดแอปของเครื่องไม่ได้

**AutoBridge แสดงสอง pane โดยไม่ใช้ ADB, Shizuku, Root หรือ Accessibility ได้อยู่แล้ว** คือโหมดแบ่งจอของ
browser บนรถ (`BrowserSplitLayout`, `CarWebRenderer`): 50:50, 60:40, 65:35 และลากเส้นแบ่งเองได้ ใช้กับเนื้อหาเว็บเท่านั้น

เรื่องความปลอดภัยที่พบระหว่างตรวจ (ไม่ได้แก้): `SafetyEnforcement.BLOCK_WHEN_MOVING` เป็น `false`
และ `DuoScreenScreen` ไม่ได้ตรวจสถานะจอดรถ ปัจจุบันจึงไม่มีอะไรบังคับว่า DuoScreen ใช้ได้เฉพาะตอนจอด

## 2. ความเป็นไปได้ของ Wayondroid

| หัวข้อ | สิ่งที่พบใน source |
|---|---|
| Engine | `tawcroot` ดัก syscall ด้วย seccomp, `binderd` จำลอง binder ไม่ใช้ root จริง |
| จำนวน process | `docs/rootless.md`: "A booted guest runs 60+", "Blocking for real use" README ไม่ได้บอกเรื่องนี้ และไม่พบโค้ดที่แก้ |
| จอ | รับหนึ่งหน้าต่างต่อ guest (`Client::toplevel_surface()`) ออกเป็น `vinefb` ไฟล์เดียว |
| ทิศทางจอ | `DisplayPlanner` ให้จอแนวตั้งเสมอ ใช้กับจอรถแนวนอนต้องแก้ |
| Input | touch เป็นสัดส่วน 0..1 สูงสุด 10 นิ้ว, มี Back/Home **พิมพ์ได้เฉพาะ ASCII พิมพ์ไทยไม่ได้** |
| Split screen | ไม่มีคำสั่ง split/freeform, `launch` เปิดแอปแบบปกติเท่านั้น |
| IPC | `VineService` เป็น `exported="false"` และ `onBind` คืน `null` แอปอื่นต่อเข้าไม่ได้ |
| RAM | เอกสารประเมิน 1.5–2 GB ต่อ guest |
| เครื่องที่รองรับ | arm64, page 4 KB (16 KB รันไม่ได้) ผู้พัฒนาทดสอบแค่ Galaxy S24 / Android 17 |
| สถานะ | alpha, README ระบุว่าบางครั้ง boot ค้าง |

### Blocker: Phantom Process Killer

- เพดานใน AOSP คือ 32 ตัว **รวมทุกแอป** และการอยู่หน้าจอหรือมี foreground service ไม่ได้ยกเว้น แค่ถูกฆ่าทีหลังแอปอื่น
  ([PhantomProcessList.java](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/main/services/core/java/com/android/server/am/PhantomProcessList.java))
- process ที่เก่าที่สุดของแอปถูกฆ่าก่อน ใน guest คือกลุ่ม init และ service พื้นฐาน จึงน่าจะล้มทั้ง guest
- การปิดเพดานต้องใช้ ADB (Android 12/13) หรือสวิตช์ใน Developer options (Android 14+)
- กระทบ Android 12 ขึ้นไปที่ใช้ค่า AOSP เดิม รวมถึง Pixel และ Samsung โดยหลักการ
  มีรายงานจากผู้ใช้ Termux บน OxygenOS/ColorOS 15 ด้วย ยังไม่ได้ทดสอบ OEM ใดด้วยตัวเอง

### License

Wayondroid เป็น GPL-3.0 (`tawcroot` เป็น MIT, QEMU เป็น GPL-2.0+) พัฒนาต่อจาก VineOS (`com.hexadecinull.vineos`)
รวมโค้ดเข้า AutoBridge แล้วต้องเผยแพร่ทั้งแอปภายใต้ GPL-3.0 ซึ่งติดที่ `app/libs/aauto.aar` ไม่มีไฟล์ license
ถ้าทำต่อควรเป็นแอปแยก (GPL-3.0 พร้อม source) ที่คุยผ่าน AIDL และให้ผู้รู้กฎหมายตรวจก่อนเผยแพร่

## 3. Guest เดียวหรือสองชุด

Guest เดียวดีกว่า แต่ guest เดียวก็เกินเพดานแล้ว (60+ ต่อ 32) สองชุดจะเป็นราว 120+ และ RAM ราว 3–4 GB
ทางเลือก A, B และ C จึงติด blocker เดียวกันทั้งหมด เพราะทุกทางต้องมี guest อย่างน้อยหนึ่งชุด

## 4. Backend ที่เหมาะสมที่สุดตอนนี้

- **เนื้อหาเว็บสอง pane:** โหมดแบ่งจอของ browser เดิม ตรงเป้าหมาย "ไม่ใช้ ADB/Shizuku/Root" แล้ว
- **แอป Android ของเครื่องสอง pane:** DuoScreen กับ Shizuku หรือ ADB แบบเดิม

## 5. ไฟล์ที่เปลี่ยน

`settings.gradle.kts` (เพิ่มโมดูลเฉพาะเมื่อใส่ `-PwayondroidPoc=true`) และโฟลเดอร์ `poc/wayondroid/` ไม่มีไฟล์อื่น

## 6. ผลทดสอบบนอุปกรณ์

ทดสอบบน **Android emulator เท่านั้น** (Android 14 AOSP, x86_64, ไม่มี KVM) ยังไม่ได้ทดสอบบนมือถือหรือรถจริง

| รอบ | เปิด | รอด | ถูกฆ่าเมื่อ |
|---|---|---|---|
| 1 | 64 | 32 (ลดเหลือ 30 ในเวลาต่อมา) | ภายใน 30 วินาที |
| 2 | 64 | 32 | วินาทีที่ ~173 |
| 3 | 64 | 32 | ภายใน 9 วินาที |

ทุกรอบแอปอยู่หน้าจอ และ log ของระบบระบุเหตุผล `Trimming phantom processes` รอบที่ 1 ถูกฆ่าเรียงจากตัวเก่าที่สุดทั้งหมด
และที่ลดเหลือ 30 เป็นเพราะ POC รุ่นแรกเปิด `getprop` ระหว่างวัด ซึ่งแก้แล้ว หลังจบรอบไม่มี process ค้าง

มีอีกรอบที่กดหยุดเองก่อนครบ (ประมาณ 1 นาที ยังไม่ถูกฆ่า) จึงไม่นับเป็นผล

| ขั้นใน Phase 6 | สถานะ |
|---|---|
| 1. Developer options ปิด | ทำแล้วบน emulator (ไม่เคยเปิด) |
| 2. ไม่มี Shizuku/privileged service | ทำแล้วบน emulator |
| 3. Reboot | ใช้การ boot ครั้งแรกจาก image ใหม่ |
| 4. เปิด guest | ไม่ได้ทำ: ไม่มีเครื่อง arm64 และแค่จำนวน process ก็เกินเพดานแล้ว |
| 5–10. แอป, split, surface, input, Android Auto, จอดรถ | ไม่ได้ทำ เพราะต้องผ่านข้อ 4 ก่อน |

Test ฝั่ง host ของ Wayondroid เองผ่าน: display 44, Wayland 57, rootless helper 74 ข้อ (ใช้ process จำลอง ไม่ใช่ Android จริง)
ส่วน test ของ `tawcroot`/`binderd` ไม่ได้รัน เพราะ dependency อยู่บน codeberg.org ที่เครือข่ายนี้ไม่อนุญาต

## 7. การยืนยันว่าไม่ใช้ ADB

ไม่มีการแก้ setting ใดเพื่อให้ผลผ่าน บน emulator `development_settings_enabled` ไม่มีค่า (ไม่เคยเปิด) และ
`max_phantom_processes` เป็น 32 ตามเดิม แต่ `adb_enabled` เป็น 1 เพราะใช้ ADB ติดตั้งและอ่าน log
ผล "ถูกฆ่า" จึงใช้เป็นหลักฐานได้ แต่ถ้าผลออกมาผ่าน จะนับไม่ได้
เรื่องนี้แยกจาก Developer mode ของแอป Android Auto ซึ่งไม่ได้แตะเลย

## 8. Performance

ไม่ได้วัด CPU, RAM, GPU, FPS, latency, boot time, ความร้อน และแบตเตอรี่ เพราะไม่มี guest ที่รันได้

## 9. ข้อจำกัดของผลนี้

- จำนวน "60+" มาจากเอกสารของ Wayondroid ไม่ได้นับเอง
- เวลาที่ Android กวาด process ไม่คงที่ รอบสั้นที่รอดจึงไม่ใช่หลักฐานว่าผ่าน (ตอนแรกตั้งไว้ 180 วินาที แต่เจอรอบที่ถูกฆ่าที่วินาทีที่ ~173 จึงขยายเป็น 660)
- `sleep` แทนได้แค่จำนวน process ไม่ได้แทนภาระ CPU หรือ RAM ของ guest

## 10. Regression

| รายการ | ผล |
|---|---|
| Unit test `app` (safe + personal) และ `obd` | 3,225 ผ่าน, 0 ไม่ผ่าน |
| Unit test `duoscreen` และ `common` | ผ่านทั้งหมด |
| Build `safe` และ `personal` debug | ผ่าน |
| Lint `safe` | ผ่าน |
| ตรวจ manifest ฉบับ Play และรายการ Android Auto | ผ่าน |
| POC: unit test 12 ข้อ, build, lint | ผ่าน |

ยังไม่ได้ทดสอบ DuoScreen, Shizuku, Wireless ADB, mirroring, media, browser และการต่อ Android Auto บนเครื่องจริง
แต่โค้ดของส่วนเหล่านี้ไม่ได้เปลี่ยน

## เงื่อนไขที่จะกลับมาทำต่อ

แอปทดสอบให้ผล `PROCESS_LIMIT_CLEARED` บนมือถือจริงที่ปิด Developer options หรือ Wayondroid ลดจำนวน process ให้ต่ำกว่าเพดานได้
จากนั้นจึงลอง boot guest ด้วยแอป Wayondroid เอง แล้วค่อยออกแบบ IPC, จอแนวนอน, split screen และการพิมพ์ไทย
