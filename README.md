# Seer 技术切片

从「思亦 Seer」Android 客户端里抽出来的两块实现，单独开源：

| 模块 | 做什么 | 关键约束 |
|---|---|---|
| **AI 控机** | 截屏 → 模型给坐标 → 无障碍服务执行，像人一样点手机 | 不 root、不刷机、不读聊天记录 |
| **云构建** | 手机提交配置 → GitHub Actions 编译 → 回传 APK 直链 | 服务器不跑 gradle、不留源码 |

这两块都在真机上跑了大半年，踩的坑写在各自目录的 README 里。

不含的内容：业务代码、API 密钥、服务端域名、广告配置、数据库结构。

## 目录

```
android/control/        视觉控机
├── README.md           设计取舍、坐标换算、动作降级链、三个必踩的坑
├── MobileAgentAccessibilityService.java   手势 + 可靠输入
└── AgentLoop.java      截图 → 模型 → 执行的循环（从业务里摘出来重写的）
android/cloudbuild/     云构建
├── README.md           为什么不用手机编译、串行队列、进度怎么拟合
└── CloudBuildApi.java  提交 / 轮询 / 源码上传（依赖已解耦）
server/
├── README.md           部署与安全边界
├── build_api.php       分发 + 排队 + 扣费 + 源码中转
└── config.sample.php   配置样例
```

## 两个设计决定

### 控机不用 root

root 确实什么都能做，但代价是用户得解 BL 锁、刷 Magisk、承担变砖和银行 App 检测的风险。为了一个助手去刷机，绝大多数人不会做。

无障碍服务是系统给的合法通道，覆盖率 100%，代价是两个短板：

- **点击是"盲点"**：屏幕坐标点下去，点没点中没人知道。解法是每步都截图，让模型看着结果决定下一步。
- **输入不可靠**：`ACTION_SET_TEXT` 被很多输入框忽略，`ACTION_PASTE` 又依赖剪贴板。解法是一条三级降级链，见 `android/control/README.md`。

### 云构建不放在手机上

手机上跑 gradle 要 JDK + aapt2 + d8，还要几个 G 内存，编译一次十分钟起步，中端机直接热降频。

放到 GitHub Actions：免费额度够用，一次编译 2–4 分钟，产物只有 3MB。服务器只做三件事——**扣费、排队、把配置转发给 GitHub**，不碰编译，虚拟主机都能跑。

## 可以直接抄的地方

- `MobileAgentAccessibilityService.java` 整个文件，放进工程 + 声明一个无障碍服务就能用
- `build_api.php` 的 `charge_fish()`：一条 SQL 做原子扣费，并发下不会扣成负数
- 云构建的 `watchAndInstall()`：串行队列 + 指数退避，避免多个构建互相挤掉

## 许可

MIT。用得上就拿走，不用署名。
