# Presto

**DNS 性能测试与流媒体诊断**

[English](README.md) | 简体中文

Presto 是一个独立、免费、开源的项目，使用公开的 Apple TV 预告片，帮助你了解 DNS 解析、媒体交付及流媒体播放表现。

Presto 提供两个相互独立的客户端：Android TV 原生应用及 Windows 命令行工具。两者采用一致的测量原则及部分可移植数据格式，同时拥有各自的功能、版本及发行周期。

使用 Presto 无需 Apple 设备、Apple 账户或 Apple TV 订阅。

## Android TV

Presto for Android TV v0.2.2 将受控媒体交付测量及播放诊断带到电视上，提供专为遥控器操作设计的原生界面。本次更新支持从性能测试结果和历史记录导出 Clash Meta 配置。

### 性能测试

在明确的测量条件下，比较不同 DNS 服务及其实际观测到的媒体交付表现。

- 比较当前网络 DNS 与选定的 DNS 服务。
- 配置受支持的 DNS 协议、网络连接及媒体 IP 版本。
- 测量完整视频分片的交付情况、下载成功率及下载速率。
- 查看 DNS 解析及观测到的 CDN 连接证据。
- 导入并执行兼容的测量计划，开展受控实验。
- 查看、管理及导出性能测试报告。
- 将实际测量的普通 DNS 配置导出到 Clash Meta，创建独立的 DIRECT 配置。

标准性能测试优先比较按时下载率，而非仅依据下载速率进行排名。

### 播放

在 Presto 内播放公开的 Apple TV 预告片，并查看单次播放会话的实际表现。

- 浏览作品并选择可用的预告片。
- 播放前选择 DNS 服务；播放期间选择播放器支持的视频和音频轨道。
- 查看实时播放诊断及已记录的事件。
- 查看视频及音频特征、媒体码率、下载速率、缓冲及掉帧情况。
- 查看观测到的 DNS、CDN 服务商、位置及媒体连接信息。
- 查看起播时间、卡顿及其他会话结果。
- 查阅保存在本地的播放报告。

包括 4K、Dolby Vision 和 Dolby Atmos 在内的媒体格式支持取决于实际可用的预告片、兼容的媒体选项及设备能力。

播放报告描述的是 Presto 内的播放会话，不测量 Apple TV 官方应用中的播放表现。

### 其他功能

- **历史记录：** 独立管理性能测试及播放记录。
- **网络诊断：** 查看本地可获取的网络信息，不修改网络设置或执行测速。
- **外观：** 浅色、深色及自动。
- **语言：** 简体中文及英语。
- **图片素材：** 应用位于前台时预先准备作品图片，并按需加载。
- **可选在线 CDN 位置查询：** 获得单独授权后估计 CDN 服务器的位置。

### 开始使用

从 [GitHub Releases](https://github.com/aud-sin/presto/releases) 下载适用的 Android TV APK，并通过设备支持的安装方式进行安装。

需要 Android TV 8.0 (API 26) 或更高版本。请参阅对应版本的发行说明，了解已验证的兼容性、安装要求及已知限制。

Presto 无须修改系统 DNS 设置。性能测试及播放需要满足相应的网络条件，包括无 VPN 环境。

### 使用文档

- [Android TV 用户指南](docs/user-guide.zh-CN.md)
- [测量指标参考](docs/measurement-reference.md)
- [隐私政策](android/privacy/PRIVACY.zh-CN.md)
- [Android 开发及实现文档（英文）](android/README.md)

## Windows CLI

Presto for Windows 是一个 Python 命令行工具，用于受控 DNS 性能测试及 CDN 交付研究。

Windows CLI v0.2.1 在 v0.2.0（CDN Intelligence Update）基础上支持：

- DNS 筛选及完整分片性能测试。
- 可复现的测量计划及共享测量预算。
- 经过媒体对象等价性验证的 HLS Pathway 比较。
- 基于证据的 CDN 归因。
- 可选外部网络归因查询。
- 有限的 HLS Content Steering 观测。
- 结构化 JSON、CSV 报告及兼容测量结果的汇总。

Windows CLI 无须依赖 Android TV 应用。

### 开始使用

安装 [uv](https://docs.astral.sh/uv/getting-started/installation/)，并参阅 [Windows CLI 使用指南（英文）](docs/windows-cli.md)。

在 PowerShell 中进入仓库检出目录，执行以下命令：

```powershell
uv sync --locked
uv run --locked presto doctor
uv run --locked presto resolvers
uv run --locked presto benchmark --mode quick
```

Quick 模式提供暂定的连接及范围下载观测结果。若需比较完整分片的交付表现，请使用 Standard 模式。

### 技术文档

- [Windows CLI 使用指南（英文）](docs/windows-cli.md)
- [性能测试方法（英文）](docs/benchmark-method.md)
- [报告及测量计划格式（英文）](docs/report-format.md)

## 理解测量结果

Presto 旨在帮助用户了解流媒体交付情况，而非推荐在所有环境中都最快的 DNS 服务或 CDN。

性能测试结果取决于选定的媒体、网络条件、DNS 解析结果、交付节点及测量覆盖情况。成功的性能测试并不能保证播放流畅且无卡顿。

播放诊断描述单次会话中实际可观测到的表现。媒体声明、请求选项、实际生效的媒体特征及设备物理输出并不一定相同。

CDN 归因及位置信息取决于可用证据。IP 位置估计无法独立验证服务器的实际物理位置。

公开预告片与完整节目可能采用不同的媒体及交付方式。Presto 不是通用网络测速工具、流媒体加速器、自动 DNS 优化工具或订阅内容客户端。

## 隐私

Presto for Android TV 不收集遥测数据、不展示广告、不进行广告追踪，也不会自动上传诊断报告。

报告保存在本地。是否导出性能测试报告以及导出到哪里，由你决定。播放报告仅供本地查看及管理。

性能测试、播放及相关功能会根据需要与 Apple、DNS 服务及内容分发网络通信。展示图片素材还需要发起图片请求。这些服务可能获知你的连接来源 IP 地址。

可选在线 CDN 位置查询默认关闭，需要单独授权，仅供年满 18 岁的用户使用。你可以在设置中撤回授权。

有关数据处理、外部服务、保留期限及你的选择的更多信息，请参阅 [Android TV 隐私政策](android/privacy/PRIVACY.zh-CN.md)。

Windows CLI 是独立的客户端，拥有自身的网络行为、本地文件及报告管理方式。有关适用的技术及隐私信息，请参阅 [Windows CLI 使用指南（英文）](docs/windows-cli.md)。

## 第三方服务与数据来源

Presto for Android TV 可选择使用 [FreeIPAPI](https://freeipapi.com/) 估计 CDN 服务器的位置。使用此服务须遵守其[使用条款](https://freeipapi.com/terms)及[隐私政策](https://freeipapi.com/privacy)。

**[IP Geolocation by DB-IP](https://db-ip.com/)**

FreeIPAPI 将 IP Geolocation by DB-IP 列为其数据来源之一。该数据来源采用 [Creative Commons Attribution 4.0 International（CC BY 4.0）](https://creativecommons.org/licenses/by/4.0/) 许可证。

Presto 可能对地理名称进行规范化或本地化处理，以供界面展示。

第三方内容、服务及素材仍受各自适用的权利及使用条款约束。Presto 的软件许可证不对第三方素材或服务重新授予许可。

## 技术反馈

你可以通过 [GitHub Issues](https://github.com/aud-sin/presto/issues) 报告可复现的问题或提出改进建议。

请注明相关客户端、版本、运行环境及问题复现步骤。提供诊断信息是可选的。

**分享诊断信息前，请注意：**

- 检查报告、截图或日志中的内容。
- 在适用情况下，优先分享经过检查的脱敏性能测试报告。
- 脱敏报告并不一定是匿名报告，其中可能仍保留 DNS 地址、CDN 公网 IP 地址及精确的测量时间戳。
- 请勿公开未经脱敏的诊断报告、凭据、带签名的媒体 URL 或不必要的私有网络信息。

通过 GitHub Issues、评论及附件提交的信息可能公开可见，也可能被其他人员复制或保留。

GitHub 根据其自身的[隐私声明](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement)处理相关信息。

如需咨询隐私相关事项，请参阅 [Android TV 隐私政策](android/privacy/PRIVACY.zh-CN.md)中的联系方式说明。请勿通过公开 Issues 提交敏感个人信息。

## 发行与开发

Android TV 与 Windows CLI 独立维护各自的发行版本。

- [GitHub Releases](https://github.com/aud-sin/presto/releases)
- [版本变更记录（英文）](docs/changelog.md)

## 许可证

Copyright © 2026 Aud.

Presto 采用 Apache License, Version 2.0 许可证。

[完整许可证文本](LICENSE) · [版权及第三方声明](NOTICE)

## 致谢

Aud 是 Presto 的主要作者及维护者。

OpenAI ChatGPT 和 Codex 协助完成了项目构思、技术研究、架构设计、开发、测试及文档编写。

Aud 独立于 OpenAI 和 Apple 维护 Presto。

Presto 与 Apple 不存在关联关系，亦未获得 Apple 的认可或赞助。
