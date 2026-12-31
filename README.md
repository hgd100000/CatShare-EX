# CatShare EX

基于 [kmod-midori/CatShare](https://github.com/kmod-midori/CatShare) 的增强分支，在保留互传联盟（MTA）基础文件互传能力的同时，加入 **NFC 碰一碰互传**、全新 **Material 3** 界面及多项体验优化。

- **包名**：`dev.neet.catshare.ex`（与原版互不冲突，可共存）
- **当前版本**：`1.6.2`（`versionCode 9`）
- **支持系统**：Android 10（API 29）及以上

## 相比原版的主要变化

- **NFC 碰一碰互传**：支持互传联盟（`A00000097801` / `D15600015101`）碰一碰发送，以及 OPPO / 一加 `0x9999` 碰一碰接收；NFC 开启时首页顶部显示提示条，NFC 碰一碰始终自动接收。
- **全新 Material 3 界面**：
  - 首页改为底部固定发送按钮 + 实时进度卡片 + 接收历史卡片（支持 APK 图标与图片缩略图、文件删除置灰提示、单条移除与「清空历史」）。
  - 所有设置统一收敛至设置页并按权重分组排序，新增广播品牌 ID 自定义、MAC 获取模式、电池优化白名单入口。
  - 分享面板改为居中预览卡片 + 底部自适应跟手设备列表（任意位置上划展开）。
- **前后台无缝交接与确认弹窗**：前台使用应用内 MD3 进度卡片与底部确认弹窗，切到后台自动转为系统通知 / 实时通知。
- **后台与休眠优化**：无常驻 WakeLock，息屏自动暂停低功耗发现扫描，分享面板切后台或息屏自动释放预热 Wi-Fi Direct 群组。
- **快捷入口与通知改进**：支持系统一级分享菜单 Direct Share（更新后保留快捷方式）、控制中心磁贴长按直达首页、接收完成通知支持「打开 / 关闭」按钮与超时清除。

## 功能

- [x] 蓝牙发现与后台广播（支持自定义品牌 ID）
- [x] 文件接收与发送（支持手动 MAC、系统权限、Shizuku、Root 四种方式获取 `p2p0` MAC）
- [x] NFC 碰一碰互传（发送 / 前台接收；AOSP 或无官方互传冲突机型保留后台 `NDEF_DISCOVERED` 唤起）
- [x] 文本传输（两侧均为 CatShare 时直接复制至剪贴板；发送至官方设备时自动降级为 `.txt` 文件）

## MAC 地址获取方式（按优先级）

1. **手动配置** - 在设置中输入 `p2p0` 的 MAC 地址（可通过 `adb shell ip addr show p2p0` 查看）。
2. **系统权限** - 已授予 `android.permission.LOCAL_MAC_ADDRESS` 的系统签名环境。
3. **Shizuku / Root** - 在设置中切换对应模式并授权自动读取。

## 已知说明

- 部分厂商官方互传（如 ColorOS / 一加）会先通过 BLE 广播判断文本接收能力位，目前暂不支持从官方互传直接发送明文文本到本应用。
- 部分 Samsung 设备的 Wi-Fi Direct MAC 可能周期性变动，手动配置可能失效。
- 在 ColorOS 等自带官方互传/公交卡读卡的机型上，NFC 接收需保持 CatShare EX 在前台（或长按控制中心磁贴快速进入首页）。

## 问题反馈

提交 Issue 时请尽量附上操作步骤与 `adb logcat` 日志：

```shell
adb logcat --pid $(adb shell pidof -s dev.neet.catshare.ex)
```

<details>
<summary>Debug 包日志命令</summary>

```shell
adb logcat --pid $(adb shell pidof -s dev.neet.catshare.ex.debug)
```

</details>
