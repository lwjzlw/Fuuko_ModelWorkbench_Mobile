# MW Mobile

在 Android 手机上用 AI 读文件、整理资料、写代码。手机可以独立使用，也可以连回自己的电脑，接着处理桌面上的任务。

[**下载 Android 安装包**](https://github.com/lwjzlw/Fuuko_ModelWorkbench_Mobile/releases/latest) · [Windows 版](https://github.com/lwjzlw/Fuuko_ModelWorkbench) · [从源码构建](BUILD.md)

## 能做什么

- **处理项目**　把文件或图片交给 AI，总结内容、修改项目文件、记录待办。项目记忆可以带到下一次对话。
- **管理手机**　查看权限、预览要清理的文件，或确认一次点击、滑动。清理范围和实际动作由你决定。
- **开发和接续**　按需在手机上运行 Codex、Claude Code 或 Qoder 国内版。连接自己的电脑后，还能查看电脑任务，把对话内容带到另一端的草稿。

## 你来做这三步

1. **安装**　在 Android 8.0 或更高版本的手机上打开上方下载页，选择 `MW-Mobile-*.apk` 安装。
2. **接入模型**　打开 **Mobile → ⋯ → Mobile 设置 → 添加来源**。让 AI 帮你查好协议和基础地址，按提示填写，自己在应用里输入 API 密钥。点「获取模型列表」选择模型并保存。已有配对电脑也可选「从电脑接收」。在线调用会消耗你的服务额度。
3. **说出任务**　例如「读一下这个项目，列出还没做完的事，先别修改文件」。需要登录、授权或删除文件时，核对内容后再确认。

只想在手机上对话，完成前两步就能开始。无需先装 Termux、搭服务器或开启无障碍。

## 配置和排错交给 AI

第一次接入时，可以把下面这段复制给电脑上已有的 AI 助手。把方括号里的内容换成自己的需求，不要粘贴密钥、密码或验证码。

```text
请帮我配置 MW Mobile，项目在 https://github.com/lwjzlw/Fuuko_ModelWorkbench_Mobile
我用的模型服务是 [服务商]，想在手机上 [对话 / 写代码 / 连接自己的电脑]。
只配置我需要的功能。请查清协议、基础地址和模型 ID，告诉我在手机上怎么填。
能在电脑上完成的检查和配置请直接做，需要我操作手机时，一次告诉我一步。
登录、输入密钥和系统授权由我完成。涉及费用、对外开放服务或删除数据，先问我。
最后验证连接和所选功能，说明哪些已通过，哪些还没验证。
```

<details>
<summary>可选功能、权限和给 AI 的技术资料</summary>

- **模型**　支持 Chat Completions、Responses、Anthropic Messages。基础地址包含所需版本路径，末尾不加接口名。列表不可用时可手填模型 ID。在线请求可能包含对话、项目记忆和所选附件。
- **文件和操控**　`/phone` 查看权限，`/clean` 选择子目录并预览，`/control` 确认单次动作。「管理所有文件」会扩大共享存储访问范围。无障碍可发送手势，避开支付、登录及授权页面，用完可关闭。移走文件不释放空间，永久删除无法撤销。
- **手机开发**　`/dev` 打开 Termux 配置，`/login` 检查或登录 CLI。授权后 MW 可调用 Termux 并接触其中的项目和账号资料。普通项目可在「对话设置」中选择仅聊天、只读或完整工具。
- **连接电脑**　按 [Workstation 网关说明](https://github.com/lwjzlw/Fuuko_ModelWorkbench/blob/main/mobile_remote/README.md) 部署。手机左上角切换到 Workstation，核对完整 HTTPS 地址后绑定，用电脑端口令配对。绑定后无法直接换域名。USB 导入需先配对，再由电脑端选择来源发送。
- **升级**　需要系统 WebView。可用同版本的 `.apk.sha256` 核对安装包。公开版包名为 `io.github.fuuko.mw`，其他包名或签名的版本无法直接覆盖，数据不会自动迁移。卸载或清除数据前请先导出重要内容。

</details>

[MIT 许可](LICENSE) · [KaTeX 许可](mobile_remote/web/vendor/katex/LICENSE)
