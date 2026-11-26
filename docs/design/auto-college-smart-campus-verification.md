# AUTO_COLLEGE 智能校园验收记录

本次验证针对 Android 开发分支。代码保留上游包名 `com.upcpocket.next` 与版本 `2.1.0 / 41`。已检查的产物为 Debug universal APK，由本机调试证书签名；工作区没有长期 Release 签名配置。

| 检查 | 结果 |
| --- | --- |
| 模块边界与宿主构建 | `checkModuleBoundaries` 与 `:app:assembleDebug` 通过。 |
| Gradle 定向测试 | 69 项通过。范围包括 v4 待办迁移、账号切换、过期任务动作、去重、当前周同步、分节录音窗口、余额阈值、QQ 通知过滤、服务目录、VPN 门控、后台提醒、机构登录入口和考试时间解析。 |
| 智慧树列表协议 | 使用合成响应执行应用的生产 JavaScript，5 项通过，覆盖共享课与校内课、补考、分页完整性、跨课程结果拒绝、登录及试卷页面排除。 |
| 模拟器上的录音 | Android 17 x86_64 模拟器。测试页面提前准备一次，屏幕进入 Dozing，两节短课自动开停，课间不采音。检查连续编号的两个 M4A 和各自时长。 |
| 模拟器上的音频与识别 | AAC 测试片段封装和解码成功。本机合成中文课堂通知，实际调用已校验的 Whisper 多语言模型，提取到考试，并保存可回听的时间偏移。三项模拟器测试均通过。 |
| 正常使用入口 | 在模拟器安装完整 APK，从首页点「设置 → 智能校园」，核对课表和余额状态、智慧树开关、QQ 通知授权和课堂录音入口。 |
| APK 内容 | 四种 ABI 均含课堂转写 JNI。模型按需下载；测试音频未打入宿主 APK。核对了 whisper.cpp、模型和算子许可。 |

本次没有在用户手机安装 APK 或更改设置。此前在微信小程序公开资料页核对了两款目标的账号原始 ID。开发机没有用于本轮验收的本人学校会话，实际作业和余额、学校 VPN 登录退出、应用自动跳到微信目标小程序，以及手机厂商长时间后台调度仍待实测。

## 本地测试包

- 文件为 `app/build/outputs/apk/debug/app-debug.apk`，150319188 字节。
- APK SHA-256 为 `2337656be2d3b4c03e587238fe230336583572d2f1e101d9e67769d374a3976a`。
- 调试证书 SHA-256 为 `934db8918c503d3cd4bdae82399f4652557a9bdd64556d65ede98a2301ad07a3`。
- ABI 为 `arm64-v8a`、`armeabi-v7a`、`x86`、`x86_64`。保持原项目签名要求，未生成正式分发包。

## 查阅依据

实现和审查使用了根、宿主、core 和对应 feature 的局部指令，以及 [架构](../../ARCHITECTURE.md)、[内部契约](../../API.md)、[账号代次 ADR](../adr/002-account-generation-and-business-sessions.md)、[数据归属 ADR](../adr/003-data-ownership-and-schema-compatibility.md)、[隐私](../PRIVACY.md)、[构建](../BUILD.md)、[学校入口](../upc/官方入口.md)与 [M5 导航记录](../m5/README.md)。本分支决策见 [ADR 011](../adr/011-smart-campus.md)。

智慧树登录参考指定项目的 [机构 SSO 实现](https://github.com/liuxxliuxx/AUTO_COURSE/blob/298d694ba9e44bf697c38257b195db8bfb0af53e/src/main/automation/login/upc-institution.ts)，并核对了[平台学校目录](https://user.zhihuishu.com/zhsuser/accountV2/findSchoolV2?page=1&pageSize=9999)和现行学生端列表。校外接入遵循[学校 Android VPN 指南](https://appnic.upc.edu.cn/2026/0106/c25390a278486/page.htm)。
