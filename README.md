# Nagram 群签到（libxposed API 102）

一个给 **Nagram / Telegram** 用的 LSPosed 模块：**你自己手动添加签到指令**，到点它替你在指定的群组 / 频道 / 机器人会话里发出去。

- 框架：**libxposed API 102**（LSPosed 新版 API，`compileOnly io.github.libxposed:api:102.0.0`）
- 目标：**Android 17（API 37）**，`compileSdk = minSdk = targetSdk = 37`
- 宿主：Nagram 系列包名（见 `META-INF/xposed/scope.list`），顺带兼容官方客户端

---

## 和 TGAutoSign 的关系：砍掉了「自动学习」

本项目参考了 [TGAutoSign](https://github.com/wlmosv-png/TGAutoSign) 的思路（同样走 libxposed API 102、同样用裸 TL 请求发送），但**只保留手动配置这一条路**：

| 能力 | TGAutoSign | 本项目 |
| --- | --- | --- |
| 自动学习签到指令（关键词 / 按钮 / 回调数据） | 有 | **已移除**，一行都不留 |
| Hook 别人发的消息、hook 按钮点击 | 有 | **没有**，全程只 hook 一个 `Application.attach` |
| 手动添加目标 + 指令 | 有（`/jmb` 菜单） | 有（模块 App 界面） |
| 回调按钮重放 | 有 | 无 |
| 多账号 / 断网补签 / 限流退避 | 有 | 有（按条目选账号 + 自动换号） |
| 宿主版本指纹库 / 符号自愈 | 有（2.8 万行） | 无，只依赖 tgnet 稳定类名 |

代价很直接：**只能发文字指令**，签到靠「点按钮」的机器人用不了。换来的是注入面极小、几乎不会因为宿主更新而炸，也不需要那套庞大的混淆符号适配层。

---

## 一、安装

1. 装 `dist/NagramCheckIn-1.3.2.apk`。
2. LSPosed → 模块 → 启用 **Nagram 群签到** → 作用域里勾选你实际在用的客户端
   （`xyz.nextalone.nagram` 是 Nagram；用 Nagram X / 其它分支就勾对应的那个）。
3. **完全停掉** Nagram（最近任务划掉 / 强行停止），再重新打开 —— 模块只在进程启动时注入。
4. 打开「Nagram 群签到」App → 点「＋ 添加签到指令」。

## 二、配置字段

| 字段 | 说明 |
| --- | --- |
| 备注 | 只用于界面显示，可留空 |
| 目标 | `@群用户名`、`t.me/xxx`、`-1001234567890` 三种写法都行 |
| 签到指令 | 原样发送的文本，例如 `/checkin`、`/qd`、`签到` |
| 时间 | 每天几点发，`HH:mm` |
| 随机延迟 | 0~60 分钟，按「条目 id + 日期」稳定散开，不会每天同一秒发 |
| 重试次数 | 失败后隔 90 秒×第几次 再试，上限 3 次 |
| 发送账号 | 自动 / 账号 1 / 账号 2 / 账号 3；「自动」= 上次成功的号 → 当前选中的号 → 兜底 |

**目标怎么写最稳**

- 公开群 / 频道 / 机器人：`@username` 或 `https://t.me/username`（走 `contacts.resolveUsername`，一次成功后会把 peer 缓存下来，之后不再联网解析）。
- 私有群：填数字 id，形如 `-1001234567890`，**并且需要你先在 Nagram 里打开过那个会话**（access_hash 从宿主缓存里取）。

## 二·五、多账号（最容易出错的地方）

一台客户端里可以同时登录多个账号（账号槽 0 / 1 / 2）。**每个槽的会话列表、access_hash、
甚至群成员身份都是独立的**，所以「用 1 号去发 2 号才加过的群」会出现两种坑：

- 直接 `RPC 403 CHAT_WRITE_FORBIDDEN`——那个号根本不在群里；
- 或者发送成功，但消息落在**另一个账�号的聊天记录**里，你看着当前账号当然一条都找不到。

老版本把所有条目写死成「账号 1」，这就是「群里没有我的文本」的真正原因：消息是发出去了，
只不过是以另一个账号的身份发的。

现在每条都能选账号，选「自动」时按这个顺序试：

```
① 条目显式指定的号
② 这条上次成功用的号（后台到点发时，界面上选中的号可能是任意一个，跟着上次成功的才稳）
③ Nagram 当前选中的号（第一次发时用这个，最符合直觉）
④ 其余已登录的号（兜底）
```

换过号会在结果里明确写出来：`账号 2（账号 1 发不进去，自动换成账号 2）`。

### 发送后回查

每次发完会顺手调一次 `messages.getHistory` 拉该会话最近 5 条，核对「自己发的、内容一致」
的那条在不在：

| 结果 | 含义 |
| --- | --- |
| `·群内已确认` | 消息确实在群里，签到真的生效了 |
| `·群内没查到这条` | RPC 说成功但记录里没有：多半发进了别的号，或被群限制，需要人工看一眼 |

## 三、状态标志与一键手动签到

### 状态标志

每条右上角一个角标，下面一行小字给细节：

| 角标 | 含义 | 细节行 |
| --- | --- | --- |
| `✅ 已成功` | 今天已经发成功 | `今天 08:03 已发送成功 · 自动` |
| `❌ 失败` | 今天最后一次尝试失败 | `今天 08:03 发送失败 · 手动：<错误原文>` |
| `待发送` | 启用中，今天还没结果 | 无（跨天的显示 `上次 12-09 08:03 成功`） |
| `已停用` | 这条关了 | 无 |

顶部还有一行汇总：`今日：成功 1 · 失败 0 · 待发 2`。

### 一键手动签到

- **⚡ 立即签到**（整页按钮，全模块只有这一个手动入口）：把所有「今天还没成功」的启用条目立刻发一遍。已经成功的不动，不会重复刷屏。

机制上不是排队等 20 秒心跳：

```
模块 App 点按钮 → sendBroadcast(ACTION_MANUAL, {at, token})
   → 宿主里常驻的 BroadcastReceiver 立刻收到 → 派发（20 秒心跳同时兜底）
```

请求带 5 分钟有效期：Nagram 没在运行时点了不会「明天开机突然发一堆」。

## 四、它是怎么工作的

```
ModuleEntry (XposedModule)
  └─ onPackageLoaded → hook android.app.Application#attach(Context)
        └─ 拿到宿主 Context / ClassLoader → new Scheduler(ctx, cl, this).start()

Scheduler（宿主进程内，常驻广播接收器 + 20s 心跳 + 单线程 worker）
  ├─ 配置来源：模块 App 保存时广播推送 → 存进宿主自己的 prefs（nci_cache），重启不丢
  │             宿主启动发现缓存为空 → 发显式广播向模块 App 索要一份
  ├─ 触发：20s 心跳 或 ACTION_MANUAL 广播
  ├─ 判断：启用中 & 今天的 due 时间已过 & 今天还没成功 & 不在重试冷却 → 派发
  ├─ worker：TgBridge.send()
  │     ├─ peer：内存/宿主 prefs 缓存 spec → 直接拼 InputPeer
  │     │        否则 contacts.resolveUsername → 从 chats/users 的 id+access_hash 拼 InputPeer
  │     └─ 发 TLRPC$TL_messages_sendMessage（peer / message / random_id）via ConnectionsManager.sendRequest
  ├─ 结果：成功写 done_<id>=日期；420 FLOOD_WAIT 按秒数退避；其它错误按次数重试
  └─ Toast + Xposed 日志（tag: NagramCheckIn）+ 广播把 at/ok/msg/src 回传给 App 显示标志
```

**为什么全部走广播，而不是 provider / remote preferences**（这两条都实测是死路）：

| 通道 | 实测结果 |
| --- | --- |
| `ContentProvider` 查询 | `SecurityException: Failed to find provider io.github.nagramcheckin.conf` —— 宿主没声明 `QUERY_ALL_PACKAGES`，Android 11+ 包可见性让它根本看不到我们的 authority |
| `libxposed getRemotePreferences` | 读到的是**空**。API 文档写的是 "preferences stored in Xposed framework"，不是模块 App 的 `shared_prefs`，我们写进去的 targets 它看不见 |
| 广播（隐式，动态接收器） | ✅ 通。`ACTION_CONFIG` 下发配置、`ACTION_MANUAL` 手动触发 |
| 广播（显式组件，静态接收器） | ✅ 通。宿主索要配置、回传状态，显式不受包可见性限制 |

关键取舍：**不用 `SendMessagesHelper`**。它的签名在客户端各版本里被反复重写（10.x 起改成 `SendMessageParams`），一升级就废；裸 TL 只依赖 `org.telegram.tgnet.*` 里几乎不会变的两个类。

## 五、已知限制

- **Nagram 进程被杀了就不会发**。Android 上没法让别的 App 拉起它；错过的当天，下次打开 Nagram 会补签（不管多晚，当天只补一次）。
- 只支持**文字指令**。要签到的是「点按钮」的机器人 → 本模块不处理（这是移除自动学习的直接后果）。
- 私有群第一次发送依赖宿主缓存，没打开过该会话会报「找不到会话」。
- 目标客户端如果是深度魔改（自研了 tgnet 层、类名被 R8 改写），注入会被跳过或解析失败，日志里会写明原因。
- 频道里被禁言 / 无发言权时发送会失败，状态会显示 `RPC 403 CHAT_WRITE_FORBIDDEN`（还有
  `USER_BANNED_IN_CHANNEL`、`CHAT_ADMIN_REQUIRED` 等），这不是模块的问题。
- Toast 是给你确认用的，不需要可以在 `Scheduler.toast()` 里注掉。

## 六、构建

**方式 A（推荐，已验证）：不装 Gradle，只要有 JDK + Android SDK build-tools**

```bash
# 需要 build-tools 37.0.0 + platforms;android-37.x
./build_apk.sh          # 产物：dist/NagramCheckIn-1.3.2.apk（debug 签名，可直接安装）
```

脚本做的事：`aapt2 compile/link` → `javac --release 17` → `d8 --min-api 37` → 打包 `classes.dex` 与 `META-INF/xposed/*` → `zipalign` → `apksigner`。
SDK 路径依次从 `ANDROID_SDK_ROOT` / `local.properties` 的 `sdk.dir` / `../.tools/sdk` 找；`libs/libxposed-api-102.jar` 是 libxposed API 102 的 `classes.jar`。

**方式 B：Android Studio**

`settings.gradle` / `app/build.gradle` 已按 AGP 9.5.3 + Gradle 9.5.1 写好，`compileSdk 37`。你的 Studio 自带的 AGP 版本不同就按提示改 `build.gradle` 里那一行版本号即可（这条路径没有在本机验证过，方式 A 是验证过的那条）。

**想改最低支持版本**：把 `build_apk.sh` 里的 `MIN_SDK` / `TARGET_SDK`、`app/build.gradle` 里的 `minSdk` / `targetSdk` 一起改掉；`META-INF/xposed/module.prop` 里的 `minApiVersion` 是 **libxposed API 版本**（102），跟 Android 版本无关，别动。

## 七、目录

```
app/src/main/
  AndroidManifest.xml                 启动 Activity + ConfProvider + xposed 元数据
  java/io/github/nagramcheckin/
    ModuleEntry.java                  libxposed 入口，唯一 hook 点
    Scheduler.java                    定时判断 / 重试 / 补签 / 状态
    TgBridge.java                     反射 + 裸 TL：解析会话、发消息
    Push.java                         模块 App 侧：下发配置 / 请求手动签到（广播）
    ConfReceiver.java                 模块 App 侧接收器：应宿主索要回推配置、收签到结果
    StatusStore.java                  签到结果落库（供界面显示标志）
    ConfProvider.java                 备用通道（多数宿主因包可见性用不了，仅保留）
    MainActivity.java                 手动添加指令的界面
    Config.java / Target.java         配置模型与 JSON
  res/                                主题、图标、文案
  resources/META-INF/xposed/          module.prop / scope.list / java_init.list
build_apk.sh                          无 Gradle 打包脚本
```

## 八、许可与致谢

思路参考 [TGAutoSign](https://github.com/wlmosv-png/TGAutoSign)（GPL-3.0），代码为本项目重新实现。跟随上游，本项目同样以 **GPL-3.0** 发布。
