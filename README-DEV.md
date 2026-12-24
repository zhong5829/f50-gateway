# f50-remote 开发说明（README-DEV）

> 面向开发者的仓库说明：Android App（`f50app/`）、CI 工作流、以及与 MU300（F50，OpenWrt 设备，LAN 默认 192.168.77.1）设备网关 **f50-gateway** 的对接契约。
> 总体背景见 `f:\f50\F50远程管理与通话方案-调研设计.md`（短信可立即做；通话"控制面"现成、"媒体面"待 P2 音频栈）。

## 1. 仓库结构

```
f50-remote/
├── .github/workflows/
│   ├── build-app.yml        # 安卓 App CI（push main 触发 / 手动触发）
│   ├── build-audio.yml      # MU300 音频栈交叉编译（实验性 best-effort，P2 预留）
│   └── build-gateway.yml    # 设备网关 CI（由网关代理负责维护，本仓库内另行存在）
├── f50app/                  # Android 工程（Gradle Kotlin DSL，Compose Material3，单模块）
│   ├── build.gradle.kts     # AGP 8.6.1 / Kotlin 2.0.21 / minSdk 26 / targetSdk 34
│   ├── settings.gradle.kts
│   ├── gradle.properties
│   ├── gradle/wrapper/gradle-wrapper.properties   # 仅声明 8.9 发行版，不含 wrapper jar
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/f50/remote/
│       │   ├── F50Application.kt        # 通知渠道 + 依赖容器
│       │   ├── MainActivity.kt          # 底部导航（监控/短信/取件码/通话/设置），singleTask
│       │   ├── data/                    # DataStore 设置、REST 客户端、WS 长连接、模型解析
│       │   ├── service/                 # 前台服务、通知动作、开机自启
│       │   ├── ui/                      # settings/sms/takecode/call/monitor/blacklist/bluetooth
│       │   └── widget/                  # 2x2 Widget、更新器、AlarmManager 兜底
│       └── res/                         # 全中文资源、占位矢量图标、Widget 布局
└── README-DEV.md
```

## 2. CI 触发方式与产物

### build-app.yml（安卓 App）
- **触发**：push 到 `main` 且改动 `f50app/**` 或本 workflow 文件；也可在 Actions 页面手动 `workflow_dispatch`。
- **步骤**：checkout → Temurin JDK 17 → `gradle/actions/setup-gradle@v4` 安装 Gradle 8.9（**不依赖 wrapper jar**，仓库不提交任何二进制）→ `gradle -p f50app assembleDebug --no-daemon` → 上传 artifact。
- **产物**：artifact 名 `f50app-debug-apk`，内容为 `f50app-debug.apk`（Debug 签名，可直接安装）。
- **下载**：仓库 Actions → 对应 run → 底部 Artifacts → 下载 `f50app-debug-apk` 并解压。

### build-audio.yml（音频栈，实验性）
- **P2 预留**：从 `dikeckaan/mu300-linux@6f1bebdd54` 归档交叉编译 `tools/hfp`、`tools/pcmhost`、`tools/ctlset`（aarch64，尽量 `-static`）。
- **触发**：手动 `workflow_dispatch` 或改动本 workflow；`continue-on-error`，失败不影响主 CI。
- **产物**：artifact 名 `mu300-audio-tools-aarch64`（若 build.sh 成功产出 aarch64 可执行文件）。
- **内核模块 TODO**：待确认设备内核版本（当前 7.2.8）与内核头文件来源后再补充。

## 3. 本地开发

- 需要 JDK 17。
- 仓库**不提供 gradle-wrapper.jar**：请自行安装 Gradle 8.9 后执行
  `gradle -p f50app assembleDebug`；或运行 `gradle wrapper --gradle-version 8.9`
  在本地生成 wrapper（生成的 jar 属于二进制，请勿提交）。
- Android Studio 打开 `f50app/` 目录即可（Gradle JDK 选 17）。

## 4. APK 安装（OPPO / ColorOS）

1. 下载 CI artifact 解压得到 `f50app-debug.apk`，传输到手机安装，或 `adb install -r f50app-debug.apk`。
2. 首次启动授予通知权限（Android 13+ 弹窗）。
3. 进入「设置」页完成 ColorOS 引导：**自启动管理、电池不优化（允许后台运行）、锁屏显示通知**——这是 ColorOS 杀后台背景下保住前台服务的关键（见调研文档 §7）。
4. 填写网关地址（默认 `192.168.77.1:9470`）与访问令牌，点「测试连接」（GET /api/health）。

## 5. 网关 API 契约摘要（与 f50-gateway 对齐）

Base：`http://<设备IP>:9470`；REST 鉴权 `Authorization: Bearer <token>`；WS `/ws?token=<token>`。

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | /api/health | 健康检查（App「测试连接」） |
| GET | /api/status | `{ok,signal:{rsrp,sinr,pci,earfcn,…},power:{temperature,battery,…},traffic:{rx_rate,tx_rate},ts}`；字段可空，App 兼容解析并在监控页展示原始 JSON 便于排查 |
| GET | /api/sms?offset&limit | 分页短信 `{ok,total,items:[{id,from,to,time,body,read}]}` |
| POST | /api/sms | `{"number","body"}` → 202 `{ok,task:{id,status:"running\|done\|failed",ok,error}}`（App 提交后轮询任务状态） |
| GET | /api/sms/tasks/<id> | `{ok, task:{status,ok,error}}` |
| DELETE | /api/sms/<id> | 删除短信 |
| GET | /api/call/state | `{ok,state,calls:[{number,direction,state,…}]}`，state∈idle/ringing/outgoing/active/held/dialing/alerting |
| POST | /api/call/dial | `{"number"}` |
| POST | /api/call/answer / hangup | 接听 / 挂断 |
| POST | /api/call/dtmf | `{"key"}` |
| GET | /api/call/log | `{ok,items:[{type,number,time,source}]}`（最新在前，支持回拨） |
| GET/POST/DELETE | /api/blacklist | GET `{ok,entries:[…]}`；POST `{"number","note","level":"call+sms\|call\|sms"}`；DELETE 用 `?number=`（App 同时携带 JSON body 以兼容其他实现）；number 支持 `*` 后缀通配 |
| GET | /api/takecodes | `{pending:[{id,code,station,address,time,raw_sms_id}],taken:[...]}` |
| POST | /api/takecodes/<id>/taken | 单条标记已取 |
| POST | /api/takecodes/mark | `{"ids":[...]}`（App 按服务端返回的原始类型回传 id） |
| GET | /api/bt/status / devices | 状态 `{ok,status,devices:[{address,name,connected}]}` / 设备列表（字段兼容解析） |
| POST | /api/bt/scan\|pair\|connect\|disconnect\|forget | `{"address"}` |

**WS 事件 → App 行为**：
- `{"type":"sms_new","sms":{...},"code":"...","takecode":{...}}` → 「短信」高优先级通知（BigTextStyle），验证码可一键复制；刷新 Widget
- `{"type":"call_incoming","number":"..."}` → fullScreenIntent + 接听/挂断动作（POST answer/hangup）
- `{"type":"call_state","state":"..."}` → 通话页状态（事件驱动 + 手动刷新，不做 AT 轮询轰炸）
- `{"type":"call_rejected","number":"..."}` → 「拦截提醒」中优先级通知
- `{"type":"takecode_update"}` → 「取件码」通知 + Widget 刷新

## 6. 设备部署步骤指引（MU300 / F50）

1. MU300 刷入 OpenWrt 并部署 **f50-gateway**（procd 服务，见网关仓库文档），监听 9470 端口。
2. 手机与设备处于同一 LAN（设备默认 LAN `192.168.77.1`；可连设备热点或同一路由器）。
3. 在 App「设置」中填地址与令牌并测试连接；令牌的生成/查看方式以 f50-gateway 文档为准。
4. 可选（P2）：从 `build-audio.yml` 产物中取 hfp/pcmhost/ctlset 安装到设备，配合音频 extra 启用蓝牙耳机通话。

## 7. 已知假设与 TODO

- 契约已与 `f50-gateway/files/opt/f50-gateway/gateway.py` 实际实现核对（含 task/entries/devices/calls 嵌套结构、`ok:false` 语义、速率型流量字段）；`/api/bt/*` 真实字段取决于 unisoc-bluetooth 返回，App 保留兼容解析并在蓝牙页展示原始 JSON。
- `DELETE /api/blacklist`：网关只认 `?number=`，App 同时携带 JSON body 以兼容其他实现。
- `/api/sms` 分页 offset 语义按「已取条数」递增处理，客户端按 id 去重防重叠。
- Android 15+ 对 `BOOT_COMPLETED` 启动 `dataSync` 前台服务有类型限制：targetSdk 升到 35 时需改造（WorkManager 或更换 FGS 类型）。
- 来电全屏需要 `USE_FULL_SCREEN_INTENT`（已声明）；Android 14+ 未授予时自动降级为横幅通知，不影响接听/挂断按钮。
- Widget / 启动器图标均为占位矢量图，正式图标后补。
- `build-audio.yml` 中 `build.sh` 的实际参数以归档内脚本为准；若上游脚本不接受环境变量（CROSS_COMPILE/CC/CFLAGS/LDFLAGS），需按日志调整。
