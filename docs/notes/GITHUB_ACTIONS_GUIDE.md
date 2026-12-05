# GitHub Actions 自动化发布指南

本项目已在 `.github/workflows/release-apk.yml` 配置好 GitHub Actions 自动构建脚本。
推送到 GitHub 后，满足触发条件即会自动编译并发布已签名的 release APK。

## 1. 触发方式

| 触发方式 | 行为 |
| :--- | :--- |
| 推送 `v` 开头的标签（如 `v29.7`、`v1.0.0`） | 编译 release APK **并自动发布到 GitHub Releases** |
| 推送到 `main` 分支 | 仅编译并上传构建构件（CI 校验，不发布），用于提前发现编译问题 |
| 在 Actions 页面手动运行（workflow_dispatch） | 仅编译并上传构建构件，不发布 |

## 2. 签名说明（需要配置 4 个 Secrets）

仓库里**不再保存任何 keystore 和密码**。正式版统一使用新密钥 B 签名，凭据放在
GitHub → Settings → Secrets and variables → Actions：

| Secret | 内容 |
|---|---|
| `KEYSTORE_BASE64` | keystore 文件的 Base64（`base64 -w0 xxx.p12`） |
| `KEYSTORE_PASSWORD` | keystore 密码 |
| `KEY_ALIAS` | 密钥别名 |
| `KEY_PASSWORD` | 密钥密码 |

四个都配置后，CI 会把 keystore 解码到临时目录签名，构建结束立即删除。
**缺任何一个**：只编译验证，不发布 Release（避免发出用错误密钥签名的版本）。
本地构建可用同名环境变量或 `-PKEYSTORE_FILE=...` 等 Gradle 属性。

### 旧用户升级（旧密钥 A 已废弃）

Android 不允许换签名覆盖安装，所以旧版需先备份再重装：
1. 旧版：设置 → 连接与数据 → 备份，导出 zip（需要保留 API Key 时勾选“包含密钥”）；
2. 卸载旧版，安装 B 签名的新版；
3. 新版：同一位置 → 恢复，选择刚才的 zip。

## 3. 如何发布一个新版本

```bash
# 1. 确保改动已提交并推送到 main
git push origin main

# 2. 打一个 v 开头的标签并推送（标签名即版本号）
git tag v29.7
git push origin v29.7
```

3. 前往仓库的 **Actions** 选项卡查看编译进度。
4. 编译完成后，已签名的 APK（文件名形如 `LocalCueWord-v29.7.apk`）会自动出现在 **Releases** 页面：
   https://github.com/p8735489-prog/ChuBaichuan-TagAI/releases

## 4. 构建环境

- 运行环境：`ubuntu-latest`
- JDK：Temurin 17
- Gradle：使用项目自带的 wrapper（`gradle-wrapper.properties` 指定版本）
- 依赖缓存：由 `gradle/actions/setup-gradle` 自动处理

## 5. 排查构建失败

- 在 **Actions** 选项卡点开失败的运行，查看 `Build release APK` 步骤的完整日志。
- 常见问题：依赖下载超时（重跑即可）、SDK 组件缺失（runner 一般已自带 SDK 35）。
- 若只想验证能否编译、不想发布，可手动触发（workflow_dispatch）或推送到 `main`，构建产物会出现在该次运行的 Artifacts 中。
