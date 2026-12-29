# 从源码构建 MW Mobile

签名和程序源码分开保管。Windows 上使用 Python 3.11 及以上版本、JDK 17、Android SDK Platform 34 和 Build Tools 34.0.0。不需要安装桌面 MW、Gradle 或配置服务器。

## 准备

将 `JAVA_HOME` 指向 JDK，`ANDROID_SDK_ROOT` 指向 SDK。也可以传入 `--jdk` 和 `--sdk`。使用受保护、位于仓库之外的签名目录，默认是用户主目录下的 `.mw-mobile-signing`。构建会收紧这个目录的访问权限，请使用专用目录。

已有应用的维护者必须保留原签名。首次自建请用 JDK 的 keytool 创建自己的 PKCS12 文件，别名为 `mw-remote`。在独立签名目录执行以下命令，密码交互输入，证书信息由你填写。

```powershell
keytool -genkeypair -alias mw-remote -keystore mw-remote.p12 -storetype PKCS12 -keyalg RSA -keysize 3072 -validity 10000
keytool -list -v -alias mw-remote -keystore mw-remote.p12
```

在同一目录的 `password.txt` 首行保存签名密码，确保只有你和系统管理员可以读取，安全备份并远离 Git。记录上一步显示的证书 SHA-256 指纹。在仓库根目录执行下列命令，将占位值替换为自己的指纹。

```powershell
python -B mobile_remote/android/build.py --signer-sha256 YOUR_CERTIFICATE_SHA256
```

- 自建包使用自己的签名，不能覆盖官方安装，电脑公开版 USB 发送器也会拒绝不一致的 APK。
- 官方构建省略 `--signer-sha256`，脚本会核对内置的发行证书指纹。使用 `--signing-dir` 或 `MW_MOBILE_SIGNING_DIR` 指向独立的签名目录。
- 版本号与版本代码来自 `mobile_remote/android/AndroidManifest.xml`。构建检查权限、签名、对齐和资产哈希，默认输出到 `mobile_remote/android/dist/`，不覆盖已生成的同版本 APK。试编译可加 `--candidate --work-dir work/candidate`。
- 运行 `python -B -m unittest discover -s tests` 执行离线检查。运行构建后，核对同版本的 APK 和 SHA-256 校验文件。请勿提交构建临时目录、签名材料或本机回执。

## 目录

`mobile_local` 包含手机本机工作区、项目和开发工具。`mobile_remote/android` 包含应用入口、工作区切换、原生桥和资源。`mobile_remote/web` 仅含 APK 渲染需要的公共资源。电脑端网关与网页在[桌面仓库](https://github.com/lwjzlw/Fuuko_ModelWorkbench)单独维护。

## 1.7.1 联调

导入一段包含工具输出的长会话，检查接续时能否保留最近的完整问答。一次选择多张图片，核对主模型与复核模型收到的图片顺序和本次授权范围。

先在未绑定的设备上验证 Mobile 启动、本机项目、附件快照和 `/qq` 只读扫描。配置 Workstation 是可选步骤。会话迁移需要 Windows MW 0.7.20 或更新版本以及配套的网关和网页。

手机仅接受用户在原生界面确认的 HTTPS 域名，端口固定为 443。在线会话使用同一个站点的 `/mw/api/session/import` 和 `/mw/api/session/export`。按需在该站点部署独立的 `/mw/inbox/` 收件箱，在 Windows 配置中将 `remote_inbox_host` 设为同一域名。请按[网关说明](https://github.com/lwjzlw/Fuuko_ModelWorkbench/blob/main/mobile_remote/README.md)配置请求体大小、配对验证和存储目录。

用合成会话、附件和未发送草稿分别验证双向迁移、暂存领取和重复导入。检查源记录保留、目标会话唯一、附件一致及未触发模型请求。无障碍测试使用专用测试应用，核对目标窗口、截图授权、停止和跨应用拒绝，结束后恢复设备原有权限。
