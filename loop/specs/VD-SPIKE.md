# VD-SPIKE：PhoneGo 虚拟屏方案在我们的引擎上能不能跑（2026-11-18，emulator-5560，AVD pa-t5a-clean，API 34）

tt 定：PhoneGo 的模式（虚拟屏执行 + 聊天里 live frame + hands-off 主屏后备）直接接进来。
参考：HKUDS/PhoneGo c46fc0b（MIT），本地 clone /Users/cc/code/esp32/refs/phonego；helper 从源码 build-helper/build.sh 构建（6789 字节）。

## 做法
- host adb 代替无线调试配对（spike 只验虚拟屏这一层）。
- `tail -f 普通文件 | CLASSPATH=pa-helper.jar app_process / com.phoneagent.helper.Main 1080 2400 420 pa`（FIFO 不行，helper 会马上 RELEASED）。
- 临时探针：M0cService 加 debug 命令 vdprobe（windowsOnAllDisplays + 按文字 ACTION_CLICK），只在 /tmp/pa-spike，不提交。

## 结果（全部通过）
| 问题 | 结果 |
|---|---|
| shell 进程能建虚拟屏 | ✅ OK display=4（PUBLIC + STEAL_TOP_FOCUS_DISABLED；setHomeSupported/IgnoreActivitySizeRestrictions 在 34 上没有，不影响） |
| 把 App 放上去 | ✅ `am start --display 4 -n com.android.settings/.Settings`；❌ helper 自己的 launch 在 34 上报 package=android does not belong to uid=2000 → 用 am start |
| 我们的无障碍能看见虚拟屏节点 | ✅ windowsOnAllDisplays 里 d4 有 Settings 窗口和全部文字 |
| 能在虚拟屏上语义点击（ACTION_CLICK） | ✅ 点「Network & internet」→ 页面跳转，读到 Internet = AndroidWifi |
| live frame 截图 | ✅ helper frame 命令 1080x2400 PNG |
| 主屏不受影响 | ✅ 主屏一直是桌面（截图 vd-spike/emulator-api34.png：主屏 / 虚拟屏首页 / 点击后） |

结论：**审批闸门（按节点 + 语义点击）可以原样跑在虚拟屏上**；shell 只用来建屏、启动 App、截 live frame。

## 要改的地方（进 spec）
- 观察：captureAppWindows / hit-test 现在只用 `windows`（主屏）→ 改成按目标 display 取 windowsOnAllDisplays[displayId]；HitTest 按 display 分。
- 启动：目标 App 用 shell `am start --display N`（不再从后台无障碍服务 startActivity → 正好绕开 vivo 拦截）。
- 设备层搬运：pairing/、AdbShell、MdnsAdbFinder、AdbPortScanner（Kotlin，MIT）+ helper 源码；NOTICE 写两行版权（2024 xuyifan-0731，2025 yangqin-jiang）。

## 真机还没验（要 tt 在场，vivo X200 / Android 17 / OriginOS 7）
1. App 内配对无线调试（要连 Wi-Fi？重启后还在不在？）
2. helper 对 DisplayManagerGlobal 的反射在 API 37 上是否还能用
3. 微信能不能在虚拟屏上跑（PhoneGo 说淘宝/京东不行 → hands-off）
4. 虚拟屏上 SetText / 输入法
