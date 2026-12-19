# Presto · Measurement reference / 测量指标参考

[English user guide](user-guide.md) · [简体中文用户指南](user-guide.zh-CN.md)

This reference explains existing approved metrics. It is not a specification for new UI fields, probes or help controls. The English and Chinese descriptions below share the same underlying measurement definitions.

本参考解释已批准的既有指标，不要求新增 UI 字段、探测或帮助控件。中英定义共享相同测量语义。

## 1. Benchmark: DNS evidence / 性能测试：DNS 证据

**Successful DNS resolution time / 成功 DNS 解析耗时.** Elapsed time of a successful relevant lookup, including applicable target lookup attempts, TCP fallback and CNAME processing when observed. For Current network DNS, this is the elapsed Android resolver call and may include cached answers; it is not necessarily a wire round-trip time. Bootstrap timing is separate from target resolution. A valid usable answer is an address eligible for the requested record type under the applicable validation rules, not merely a DNS response. Resolution rate uses the tested lookup outcomes for the group and record type. Budget-limited and network-unavailable entries that were not eligible for the tested denominator are not counted as completed lookup attempts; actual failures in tested scope remain evidence. A bootstrap failure can prevent resolution and is not a successful answer. No denominator means an unknown rate. A successful answer need not lead to a successful connection. DNS latency and answer rate support diagnosis, not an additional arbitrary ranking weight.

**成功 DNS 解析耗时。** 相应成功解析的实际耗时，包括可观测的适用目标查询尝试、TCP 回退及 CNAME 处理。当前网络 DNS 采用 Android 解析器调用耗时，可能包含缓存命中，并非必然为线路往返时延。引导解析独立于目标解析。可用响应地址指按适用验证规则符合请求记录类型的地址，不只是收到 DNS 响应。解析成功率采用相应组及记录类型的已测试结果。预算限制及网络不可用而不属于测试分母的条目不算作已完成查询尝试；实际测试范围内的失败仍是证据。引导解析失败可阻止目标解析，不属于成功响应。没有分母则成功率未知。成功响应不保证连接成功。解析耗时及可用响应率仅用于诊断，不作为任意附加排名权重。

On Android, API 29 and later can request A/AAAA separately through the selected platform resolver; earlier supported API 26–28 uses an untyped platform lookup and filters to the requested family. The app cannot infer wire protocol, recursive server, query egress, TTL, CNAME chain or cache hit from that call alone. Each submitted platform lookup is an application attempt, with no HTTP body bytes; platform-internal exchanges are not counted as separate application attempts. The earlier blocking resolver call may continue after the app's bounded wait has ended. A dynamic bootstrap uses the applicable platform policy and endpoint family; successful reuse within the valid run context is not a new query. Failed bootstrap may be retried in a later eligible context.

Android API 29 及以上可通过所选平台解析器分别请求 A/AAAA；较早支持的 API 26–28 使用不区分类型的平台查询并过滤至所需地址族。无法仅从调用确定线路协议、递归服务器、查询出口、TTL、CNAME 链或缓存命中。每次已提交的平台查询属于一次应用请求尝试，无 HTTP 正文字节；平台内部交换不单独计为应用尝试。旧版阻塞调用可能在应用有界等待结束后继续。动态引导解析使用适用平台策略及端点地址族；有效运行上下文内成功复用不构成新查询，失败可在后续合格上下文再尝试。

## 2. Benchmark: complete delivery and media deadline / 性能测试：完整交付及媒体期限

**Download success rate / 下载成功率.** A successful download completed its required body or range and passed applicable response, TLS and local route binding verification. A partially received or invalid body is not a verified complete delivery. Local binding and certificate/hostname validation do not establish a verified upstream path or byte identity across distinct CDN objects.

**下载成功率。** 成功下载完整接收所需正文或范围，并通过适用响应、TLS 及本地路由绑定验证。部分接收或无效正文不属于经过验证的完整交付。本地绑定及证书/主机名验证不证明上游路径已经验证，也不证明不同 CDN 对象字节一致。

**Download-to-duration ratio / 下载耗时比:** end-to-end elapsed seconds / actual media segment duration in seconds (`EXTINF`). A verified complete Standard segment with ratio ≤ 1.0 is on time. A complete segment with ratio > 1.0 is a successful late download. Failure or partial completion is a missed deadline. This threshold concerns segment delivery, not the onset of an actual playback stall. A range sample does not prove complete segment delivery unless it covers the complete declared segment range or complete resource with valid evidence; Quick still does not publish a Standard on-time rate.

**下载耗时比：** 端到端耗时秒数 ÷ 实际分片媒体时长秒数（`EXTINF`）。标准完整分片经过验证且比值 ≤ 1.0 时按时；比值 > 1.0 属于成功但超时的下载。失败或部分完成未满足期限。这是分片交付期限，不是实际卡顿触发条件。范围样本只有完整覆盖声明分片范围或完整资源且证据有效时才可证明完整交付；快速测量仍不发布标准按时下载率。

| Constructed example / 人工示例 | Media duration / 媒体时长 | End-to-end / 端到端 | Outcome / 结果 |
| --- | ---: | ---: | --- |
| A, complete / 完整 | 4 s | 3 s | 0.75, successful and on time / 成功且按时 |
| B, complete / 完整 | 4 s | 5 s | 1.25, successful but late / 成功但超时 |
| C, partial / 部分 | 4 s | not applicable to a complete ratio / 无完整比值 | Failed delivery / 交付失败 |

## 3. Benchmark: weighting, ranking and coverage / 性能测试：加权、排名及覆盖

Standard comparisons remain within each group and media IP family. For a comparable family-round, HTTP success is the successful verified physical jobs divided by the relevant physical jobs for each hostname. On-time rate is the complete verified logical segment slots meeting the media deadline divided by the relevant logical slots for that hostname. A hostname without usable DNS candidates contributes zero to these host-weighted rates in an otherwise comparable round. Average host rates with equal weights within a round, then average comparable rounds equally. Distinct physical jobs are not multiplied when the same request serves multiple logical slots or resolver profiles; evidence is credited to each applicable profile. Raw pooled physical transfer success and raw attempted-slot on-time fraction remain separate descriptive values. No attempted denominator is unknown, not zero. A host with no eligible endpoints in a comparable round is a defined zero contribution, not an invented physical transfer.

标准比较限定于各组及媒体 IP 地址族。在可比较地址族轮次中，HTTP 成功率按各主机名合格成功物理任务 ÷ 相应物理任务计算；按时率按各主机名经过验证且按时的完整逻辑分片槽位 ÷ 相应逻辑槽位计算。其余条件可比较而某主机名没有可用 DNS 候选时，该主机名对加权率贡献零。同一轮次各主机名等权平均，再对可比较轮次等权平均。一个请求服务多个逻辑槽位或档案时不重复执行或计量物理任务，各适用档案获得相应证据。原始汇总物理传输成功比例与原始尝试槽位按时比例独立保留。没有尝试分母为未知；可比较轮次无合格端点的主机为定义上的零贡献，不虚构物理下载。

The comparable-round rule includes finished and no-eligible-endpoint outcomes under the applicable Android contract. Discovery failure, unavailable interface/family, interrupted or budget-deferred rounds are not comparable. Ordinary transfer timeouts, truncated bodies and per-object-limit failures in comparable rounds remain failures. Admission estimates the whole planned family-round after DNS; if remaining limits cannot admit it, preserve the DNS and ordered job evidence, do not execute that deferred family-round or resume it automatically. Partial evidence from a budget-cut run is not silently discarded, but does not enter the affected ranking.

Android 适用契约中的可比较轮次包含已完成及无合格端点结果。发现失败、接口/地址族不可用、中断或预算不足未获准的轮次不可比较。可比较轮次中普通传输超时、正文截断及对象大小限制失败仍为失败。准入在 DNS 后估算整个计划地址族轮次；剩余限额不足时保留 DNS 及有序任务证据，不执行该未获准轮次，也不自动恢复。预算截断的部分证据不静默丢弃，但不纳入受影响排名。

| Standard ordering / 标准排序 | Meaning / 含义 |
| --- | --- |
| 1. Higher weighted on-time rate / 较高加权按时率 | Real-time delivery success / 实时交付成功 |
| 2. Higher weighted HTTP success / 较高加权 HTTP 成功率 | Verified complete delivery / 经过验证的完整交付 |
| 3. Lower median of per-round median complete ratios / 较低各轮完整分片耗时比中位数的中位数 | Dimensionless delivery timing; not pooled Mbps / 无量纲交付耗时，不是汇总速率 |

Ties share rank under the comparator. Without a qualifying complete segment Standard is unranked. Standard is provisional below five successful verified transfers **or** two successful rounds (a successful Standard round has at least one qualifying complete ratio). Quick is always provisional and ranks by weighted verified range completion, then descending P10 speed (median fallback where P10 is unavailable), descending median and ascending population CV, with the applicable missing-value ordering. Without a verified successful transfer Quick is unranked. Quick does not publish Standard on-time delivery. A non-provisional result meets coverage rules, not a statistical significance or permanent superiority guarantee. The display difference against Current network DNS uses the same comparable group and family; rate differences are percentage points, speed differences are Mbps.

比较器相同者共享排名。没有合格完整分片时标准未排名。成功验证传输少于五次**或**成功轮次少于两轮时标准暂定（标准成功轮次至少具有一个合格完整耗时比）。快速始终暂定，按加权验证范围完成率、P10 速率降序（P10 不可用时使用中位数）、中位数降序及总体 CV 升序，按适用缺失值规则比较；没有验证成功传输则未排名。快速不发布标准按时率。非暂定仅满足覆盖规则，并非统计显著或永久优势保证。与当前网络 DNS 的差异在相同可比较组及地址族内计算，率的差异为百分点，速率差异为 Mbps。

**Constructed weighting example / 人工加权示例:** one hostname, two comparable rounds, 1 of 1 and 1 of 4 slots on time, all five transfers complete. Weighted on-time = (100% + 25%)/2 = 62.5%; raw pooled on-time = 2/5 = 40%; HTTP success = 100%. Five successful transfers in two successful rounds meet the stated Standard provisional coverage threshold, without claiming statistical significance. / 一个主机、两轮可比较测量，分别 1/1 与 1/4 按时，五次传输全部完成。加权按时率 62.5%，原始汇总按时率 40%，HTTP 成功率 100%。五次成功传输及两轮成功轮次满足上述标准暂定覆盖门槛，不代表统计显著。

**Constructed ranking example / 人工排名示例:** A: 100% on time, 100% HTTP, 45 Mbps; B: 80% on time, 100% HTTP, 90 Mbps. A ranks above B in Standard despite lower median speed, assuming comparable and ranked evidence. / 假设证据可比较且可排名，A 按时率 100%、HTTP 100%、45 Mbps，B 按时率 80%、HTTP 100%、90 Mbps。尽管 A 中位速率更低，标准排名仍高于 B。

## 4. Benchmark: throughput and statistics / 性能测试：有效吞吐率与统计

End-to-end goodput = 8 × received media body bytes / (elapsed seconds from the applicable connection attempt start × 1,000,000). It includes TCP, TLS, header and body delivery time. Download speed is the median end-to-end goodput over qualifying successful transfers in comparable rounds, not the median of every partial or failed job. Raw failed/partial transfer evidence may still contain observed bytes or timing. This is SI Mbps, not MiB/s or maximum Internet capacity.

端到端有效吞吐率 = 8 × 接收媒体正文字节 ÷（自适用连接尝试开始的实际秒数 × 1,000,000），包含 TCP、TLS、响应头及正文交付耗时。下载速率采用可比较轮次合格成功传输的端到端有效吞吐率中位数，不对全部失败或部分任务求中位数。原始失败/部分证据仍可保留已观测字节或耗时。单位为 SI Mbps，不是 MiB/s 或互联网最大容量。

Windows payload goodput uses its own observed first-response-byte timing. Android's exact first response byte and Windows-style payload goodput remain unknown. Android after-headers goodput uses 8 × body bytes / (elapsed seconds after the response headers × 1,000,000), when the required timing is available. These are separate metrics, not equivalent first-byte measurements.

Windows 正文有效吞吐率采用自身观测的首响应字节耗时。Android 精确首响应字节耗时及 Windows 定义的正文有效吞吐率仍未知。Android 响应头之后的有效吞吐率在具有必要时间证据时采用 8 × 正文字节 ÷（响应头之后实际秒数 × 1,000,000）。这些属于不同指标，不能视为等价首字节测量。

Median is the middle ordered value or mean of the two middle values. P10 uses inclusive linear interpolation at index 0.1 × (n−1) for the applicable sorted observations; a lower P10 can reveal slower samples. Population coefficient of variation (CV) is population standard deviation divided by a positive mean, requiring at least two observations. Preserve missing P10 and CV when sample coverage is insufficient. These are descriptive statistics, not confidence intervals or a universal stability score.

中位数为排序后中间值或两个中间值的平均数。P10 对适用排序观测按索引 0.1 × (n−1) 进行包含端点的线性插值；较低 P10 可反映较慢样本。总体变异系数 CV 为总体标准差除以正数平均值，需要至少两个观测。样本覆盖不足时 P10 及 CV 保持未知。这些是描述性统计，并非置信区间或通用稳定性评分。

**Constructed example / 人工示例:** a complete 20 MB segment has 4 s of media, 2 s end-to-end transfer and headers at 0.4 s. End-to-end goodput = 80 Mbps; after-headers goodput = 100 Mbps; ratio = 0.5. The 40 Mbps of segment data per media second is not necessarily pure encoded video bitrate or a declared variant bandwidth. Exact first-response-byte timing and maximum connection capacity remain unknown. / 一个完整 20 MB 分片具有 4 秒媒体时长、2 秒端到端传输、0.4 秒收到响应头。端到端 80 Mbps、响应头之后 100 Mbps、耗时比 0.5。按媒体时长折算的 40 Mbps 不一定是纯编码视频码率或声明带宽；精确首响应字节时刻及连接最大容量仍未知。

## 5. Benchmark: nodes, usage and platform boundaries / 性能测试：节点、用量及平台边界

Observed media nodes describe the fixed hostname/address pairs actually tested. Their observed versus eligible comparable rounds can differ from the all-node resolver result. Best observed node is a diagnostic choice from qualifying completed nodes, not a DNS service ranking criterion. Standard node ordering uses observed on-time delivery, raw transfer success, complete delivery-ratio median, observed rounds and median goodput under the implemented comparator; Quick does not have a Standard on-time rate. A node result cannot establish permanent server performance. DNS address assignment, IP family and TLS verification do not prove upstream network path or server location.

已观测媒体节点描述实际测试的固定主机名/地址组合。其观测轮次与合格可比较轮次可能不同于解析器全节点结果。本次最佳观测节点从具有合格完成传输的节点中按适用规则选择，仅用于诊断，不参与 DNS 服务排名。标准节点排序按适用比较器使用按时交付、原始传输成功率、完整耗时比中位数、观测轮次及有效吞吐率中位数；快速没有标准按时率。节点结果不能确定永久服务器表现。DNS 地址分配、IP 地址族及 TLS 验证不证明上游网络路径或服务器位置。

Application usage counts HTTP response-body bytes actually received, including discovery and partial bodies, and applicable submitted request attempts. It excludes DNS wire bytes, protocol headers, socket read-ahead and other unobserved traffic. A bootstrap/platform resolver call may count as an application attempt with zero HTTP bytes. A deduplicated physical job incurs one applicable budget charge, regardless of how many logical samples or profiles receive its evidence. Budget reservations and actual usage are distinct. No media bodies or signed URLs are included in reports.

应用用量统计实际接收 HTTP 正文字节，包括发现与部分正文，以及适用已提交请求尝试，不包含 DNS 线路字节、协议头、套接字预读及其他未观测流量。引导或平台解析调用可以计一次应用尝试且 HTTP 字节为零。去重物理任务只产生一次适用预算计量，不因多个逻辑样本或档案获得证据而倍增。预算预留与实际用量不同。报告不包含媒体正文及签名 URL。

Windows v0.2.1 retains the v0.2.0 support for separately controlled multi-Pathway research and object hashing. Matching bytes across pathways require actual complete matching hashes for the applicable sampled video and initialisation objects and matching media/timeline constraints; matching names or declarations do not establish byte equivalence. Windows DNS screening establishes eligibility, not transfer ranking. Android Benchmark uses single-pathway measurement; multiple pathways, body hashes, external CDN attribution and Windows-style payload goodput are outside its report scope. The two platforms retain independent implementation and versions.

Windows v0.2.1 保留 v0.2.0 对独立受控多 Pathway 研究及对象哈希的支持。跨 Pathway 字节一致需要适用采样视频及初始化对象实际完整匹配哈希，以及匹配媒体及时间轴约束；相同名称或声明不证明字节等价。Windows DNS 筛选仅确定准入，不属于传输排名。Android 性能测试使用单 Pathway，多 Pathway、正文哈希、外部 CDN 归属及 Windows 口径正文有效吞吐率不在其报告范围。两平台实现及版本独立。

## 6. Playback: evidence layers / 播放：证据层级

| Evidence / 证据 | What it establishes / 能够说明 | What it does not establish / 不能直接证明 |
| --- | --- | --- |
| L1 Original declaration / 原始声明 | Available media characteristics / 可用媒体特征 | Current effective input or compatibility / 当前生效或兼容 |
| L2 Capability assessment / 能力评估 | Applicable support / 适用支持能力 | Successful playback / 成功播放 |
| L3 Effective renderer input and processing / 实际生效输入及处理 | Associated actual input and player path / 关联实际输入及处理路径 | Final physical output / 最终物理输出 |
| L4 Observed playback / 已观测播放 | First frame, drops, qualified waiting, other observed results / 首帧、掉帧、合格等待等 | Independent physical panel/speaker observation / 独立物理显示或扬声器观测 |
| L5 Independently verified final presentation / 独立验证最终呈现 | Applicable final output only when independently evidenced / 具有独立证据的适用最终输出 | Not inferred from L1–L4 / 不从前四层推断 |

Requested selection is the user's confirmed choice; Applied is accepted selection policy/constraint; Effective is actual associated renderer input. Selected track groups, prefetch, API success or matching labels do not establish effective identity. Do not infer final Dolby Vision, HDMI/eARC or Atmos output from input or capability evidence. / 请求为用户确认选择，已应用为接受的选择策略或约束，实际生效为真实关联的渲染器输入。已选轨道组、预下载、API 成功或相同标签不能证明实际身份。不从输入及能力推断最终杜比视界、HDMI/eARC 或杜比全景声输出。

## 7. Playback: Overview and shared live metrics / 播放：概览与共享实时指标

| Metric / 指标 | Short explanation (en-GB) | 简短解释 (zh-CN) |
| --- | --- | --- |
| Video quality / 视频质量 | The video quality currently observed at the player's video renderer input. | 当前在播放器视频渲染器输入端观测到的视频质量。 |
| Video bitrate / 视频码率 | The measured bitrate of the latest three qualifying complete video segments for the effective video rendition. | 当前实际生效视频档位最近三个合格完整视频分片的实测码率。 |
| Download speed / 下载速率 | The rate of actual audio and video media data received over the network during the latest valid one-second measurement window. | 最近一个有效的一秒测量窗口内实际通过网络接收的音视频媒体数据速率。 |
| Buffer / 缓冲时长 | The total duration of buffered media reported by the player. | 播放器报告的总缓冲媒体时长。 |

Video quality is the effective input quality with actual observed width/height and evidenced dynamic range, not the maximum device, playlist or panel resolution. It updates on applicable effective evidence changes, not a requested switch. / 视频质量为实际生效输入的质量、已观测宽高及有证据的动态范围，不是设备、播放列表或面板最高分辨率。随有效生效证据变化更新，不随请求切换直接更新。

**Video bitrate:** 8 × Σ complete logical video segment bytes / (Σ actual media seconds × 1,000,000), SI Mbps, one decimal. **Audio bitrate:** the same independent calculation for the actual logical audio track, divided by 1,000 for decimal kbps, integer. Both use the latest three qualifying distinct complete logical segments by reliable completion occurrence, duration-weighted, not a simple mean of individual rates. Include applicable container overhead; exclude init, manifest, unrelated roles, incomplete or ambiguous ranges and mixed audio/video bodies that cannot establish independent role bytes. Segment duration must be positive and reliably associated. Distinct means separate logical samples, not independent decodability or three GOPs. Complete logical byte coverage is counted uniquely, not accumulated duplicate/retry bytes. Legitimately complete local cache samples can qualify. Actual network receipt and complete logical segment bytes are separate evidence.

**视频码率：** 8 × 完整逻辑视频分片总字节 ÷（实际媒体总秒数 × 1,000,000），SI Mbps，一位小数。**音频码率：** 对实际逻辑音轨独立采用同一计算，除以 1,000 得十进制 kbps，整数。两者均采用按可靠完成发生顺序最近三个合格不同完整逻辑分片，媒体时长加权而非单独速率简单平均。包含适用容器开销；排除初始化、清单、无关角色、不完整或歧义范围，以及不能确定独立角色字节的混合音视频正文。分片时长须为可靠关联正数。独立指不同逻辑样本，不要求独立解码或三个 GOP。完整逻辑字节覆盖唯一计量，不累计重复或重试字节。合法完整本地缓存样本可以合格。实际网络接收与完整逻辑分片字节属于不同证据。

When an actual effective identity changes, reset only its sampling context. Do not restore old A samples on A→B→A or import pre-effective completed prefetch; an in-flight segment completed after the change can qualify with sufficient association. Repeated completion within the same context does not create a second independent sample. Seek, decoder recreation, pathway, DNS, URI and discontinuity changes alone do not reset the identity; revalidate affected associations. Three samples are required: known identity with fewer displays Collecting data live and Insufficient data in a final report; unreliable identity/qualification remains Unknown.

实际生效身份变化时只重置相应采样上下文。A→B→A 不恢复旧 A 样本，也不纳入生效前已完成的预下载；切换前开始、切换后完成的分片在关联充分时可合格。同一上下文重复完成不形成第二个独立样本。跳转、解码器重建、Pathway、DNS、URI 及 discontinuity 变化本身不重置身份，须重新验证受影响关联。需要三个样本：身份已知而样本不足时实时显示正在收集数据，最终报告显示数据不足；身份或资格不可靠时未知。

**Download speed:** 8 × eligible actual network media response-body bytes / (actual elapsed seconds × 1,000,000), recent one-second monotonic window, SI Mbps one decimal. Combine concurrent video and audio, count each physical receipt once (including confirmed mixed media once), count actual re-receipt and eligible partial/failed/cancelled body data before cut-off. Include legitimate media prefetch; exclude local cache, playlists, init, DNS, handshake, protocol overhead and unrelated/setup traffic. Late evidence belongs to reliably established original occurrence; do not distribute completion totals uniformly. Actual elapsed time is the denominator, not an assumed exact update interval. Incomplete window coverage does not establish exact speed, including zero. A valid empty window is 0.0 Mbps; the activity note can be No download activity or Waiting for data. Before a valid window, do not fabricate zero. This is application body receipt, not wire throughput, TCP retransmission, ABR estimate or network capacity. A valid fresh window is required after an unrecoverable observation gap.

**下载速率：** 8 × 合格实际网络媒体响应正文字节 ÷（实际经过秒数 × 1,000,000），最近一秒单调时间窗口，SI Mbps 一位小数。合并并行音视频，每次物理接收只计一次（包括确认的混合媒体一次），实际重复网络接收及截止前合格部分/失败/取消正文仍可计入。包含合法媒体预下载；排除本地缓存、清单、初始化、DNS、握手、协议开销及无关/设置流量。迟到证据归属于可靠确定的原始发生窗口，不将完成总量均匀分配。分母采用实际耗时，不假设更新恰好一秒。不完整窗口不能确定精确速率，包括零。有效空窗口为 0.0 Mbps，活动说明可为无下载活动或等待数据。有效窗口前不虚构零。这是应用正文接收，不是线路吞吐率、TCP 重传量、ABR 估计或网络容量。不可重建的观测间隙后需要新的有效窗口。

**Buffer:** player's valid total buffered media duration (`Player.getTotalBufferedDuration()`), seconds, one decimal. It is not downloaded bytes, capacity percentage, continuous timeline buffered end minus current position, or an estimate derived from speed. Valid zero differs from unknown. Low buffer, no download or a generic BUFFERING state does not establish rebuffering. / **缓冲时长：** 播放器有效总缓冲媒体时长（`Player.getTotalBufferedDuration()`），秒，一位小数。不是下载字节、容量百分比、连续时间轴缓冲终点减当前位置或根据速率推算。有效零不同于未知。低缓冲、无下载或一般 BUFFERING 状态不证明卡顿。

The five Diagnostics tabs and HUD share coherent session evidence. Effective changes are event-driven; segment metrics update on qualifying completion; speed, buffer and drops use ordinary one-second publication, not one compulsory simultaneous sample. Essential observation continues when hidden, whilst unnecessary rendering stops. Do not publish stale speed or obsolete associations on reopening; no passive update is a user interaction. / 五页诊断与 HUD 共享一致会话证据。生效变化采用事件，分片指标随合格完成更新，速率、缓冲、掉帧普通每秒发布，不要求全部指标同一时刻采样。隐藏时继续必要观测，停止无关渲染；重新打开不展示过时速率或关联。被动更新不是用户操作。

## 8. Playback: Video and Audio / 播放：视频与音频

| Metric / 指标 | Short explanation (en-GB) | 简短解释 (zh-CN) |
| --- | --- | --- |
| Resolution / 分辨率 | Observed video input dimensions and reported frame rate. | 已观测的视频输入尺寸及报告帧率。 |
| Video format / 视频格式 | The effective video input format, codec and profile, where known. | 实际生效的视频输入格式，以及能够确定的编码和 Profile。 |
| Declared bandwidth / 声明带宽 | The average and peak bandwidth declared by the associated original media variant. | 相关原始媒体 Variant 声明的平均及峰值带宽。 |
| Dropped frames / 掉帧数 | The cumulative number of dropped video buffers reported by the renderer during this session. | 本会话期间视频渲染器报告的累计掉帧数。 |
| Audio track / 音轨 | The currently effective audio track, including its known language and role. | 当前实际生效音轨，包括能够确定的语言及角色。 |
| Audio format / 音频格式 | The observed audio input format and its known encoding and layout characteristics. | 已观测音频输入格式，以及能够确定的编码和声道布局特征。 |
| Audio bitrate / 音频码率 | The measured bitrate of the latest three qualifying complete audio segments for the effective audio track. | 当前实际生效音轨最近三个合格完整音频分片的实测码率。 |
| Output mode / 输出模式 | The evidenced audio output path used by the player, not necessarily the final output of your equipment. | 有证据支持的播放器音频输出路径，不一定代表设备最终输出。 |

**Resolution and frame rate.** Effective input dimensions are pixel width and height. Reported frame rate is the valid associated input `Format.frameRate`, not measured display fps or refresh rate. Missing values remain unknown. **Video format** uses associated effective input MIME, codec, colour and original declarations where sufficient. HEVC, PQ, decoder name or absent HDR evidence alone does not prove Dolby Vision, HDR10, SDR or a profile. Dolby Vision MIME alone does not prove Profile 5. / **分辨率及帧率。** 生效输入尺寸为像素宽高，报告帧率为有效关联输入 `Format.frameRate`，不是实测显示 fps 或刷新率。缺失保持未知。**视频格式**使用充分关联生效输入 MIME、编码、色彩及原始声明。HEVC、PQ、解码器名称或缺少 HDR 证据本身不证明杜比视界、HDR10、SDR 或 Profile；杜比视界 MIME 本身也不证明 Profile 5。

**Declared bandwidth.** Use the uniquely associated original HLS Variant row for the effective video, applicable Pathway and audio combination. `AVERAGE-BANDWIDTH` and `BANDWIDTH` (Peak) are independent raw declarations; may include associated audio, not pure video rate. Display SI Mbps, one decimal. Missing average stays unknown even if peak is available; no peak fallback, native normalised Format substitute or arbitrary row. The applicable original row may change even without a changed video resolution. / **声明带宽。** 使用与生效视频、适用 Pathway 及音频组合唯一关联的原始 HLS Variant 行。`AVERAGE-BANDWIDTH` 与 `BANDWIDTH`（峰值）为独立原始声明，可包含音频，不是纯视频码率。SI Mbps 一位小数。平均值缺失仍未知，即使峰值存在；不以峰值、原生规范化 Format 或任意行替代。即使视频分辨率不变，适用原始行也可能改变。

**Dropped frames.** Applicable video renderer `DecoderCounters.droppedBufferCount` is cumulative for the session. Do not add included `droppedInputBufferCount`, deliberate skipped counts or overlapping drop notifications. Counts are aggregated across proven disjoint counter periods, using established baselines and lawful final observations. An unchanged cumulative read contributes zero new drops; a decoder replacement, seek, pause, ABR, audio switch or surface change alone does not define a new period or reset the total. Pre-first-frame valid evidence is retained; only a new session resets the measurement. Exact live integer and final zero require complete applicable coverage. Missing intermediate samples need not break proven cumulative continuity, but missed counter lifetimes or unresolved regression/overlap may. Partial live counts are Unknown rather than misleading exact values. Final report may show a reliable lower bound, e.g. At least 4 frames, or Unknown. Renderer-native drops are not physical display drops; no dropped frame rate is calculated. / **掉帧数。** 适用视频渲染器 `DecoderCounters.droppedBufferCount` 为会话累计值。不重复加其中包含的 `droppedInputBufferCount`，不加主动跳过计数或重叠通知。按确定互不重叠计数周期、明确基线及合法最终观测累计。重复相同累计值新增零；解码器更换、跳转、暂停、ABR、音轨切换、Surface 变化本身不建立新周期或重置总数。首帧前有效证据保留，仅新会话重置。实时精确整数及最终零值须具有完整覆盖。缺失中间采样不一定破坏已证明累计连续性，但错过计数器生命周期或无法解决回退/重叠可能破坏覆盖。部分实时计数用未知而非精确假值；最终报告可给可靠下限，例如至少 4 帧，否则未知。原生渲染器掉帧不是物理显示掉帧，不计算掉帧率。

**Audio track and format.** Language and role require their own association; same language or display name does not identify the same logical track. E-AC-3 JOC can support Dolby Atmos identification; E-AC-3 alone does not establish JOC. Ordinary evidenced E-AC-3 is Dolby Digital Plus, AC-3 is Dolby Digital and AAC when evidenced. Known encoding/layout may remain independently known. A count alone does not prove a layout; `16/JOC` uses 16 as a complexity index, not 16 output channels. Input sample rate is associated input evidence, independent of three-segment collection and output sample rate. / **音轨及格式。** 语言和角色需要各自关联；相同语言或名称不能确定同一逻辑音轨。E-AC-3 JOC 可支持杜比全景声识别；E-AC-3 本身不能确定 JOC。有证据的普通 E-AC-3 为 Dolby Digital Plus，AC-3 为 Dolby Digital，AAC 同样须有证据。编码与布局可独立已知；声道数量本身不证明布局，`16/JOC` 的 16 是复杂度索引而非 16 个输出声道。输入采样率是关联输入证据，独立于三个分片及输出采样率。

**Output mode.** PCM requires evidenced active PCM path; Passthrough requires evidenced applicable encoded non-offload passthrough; Offload requires positive actual offload evidence. Unknown is used if the active configuration or association cannot be established. Known output encoding, layout/configuration and rate may be displayed independently. Replacement, reuse and release need correct current association; a stale release must not clear a newer valid output. Neither configuration nor mode proves actual HDMI/eARC or receiver/speaker rendering. Atmos input and PCM output may legitimately coexist without proving or disproving final Atmos presentation. / **输出模式。** PCM 需有证据的活动 PCM 路径；Passthrough 需有证据的适用非 Offload 编码直通；Offload 需实际卸载正面证据。无法确定活动配置或关联时未知。已知输出编码、声道配置及采样率可独立展示。替换、复用及释放须正确关联，旧释放不得清除更新有效输出。配置或模式均不证明 HDMI/eARC、功放或扬声器最终渲染。杜比全景声输入与 PCM 输出可以同时成立，不由此证明或否定最终全景声呈现。

## 9. Start-up and rebuffering / 起播与卡顿

| Metric / 指标 | Short explanation (en-GB) | 简短解释 (zh-CN) |
| --- | --- | --- |
| Start-up time / 起播耗时 | Elapsed time from confirmed playback initiation to the first qualifying video frame presented by the player. | 从正式确认开始播放至播放器呈现首个符合条件的视频帧所经历的时间。 |
| Rebuffering count / 卡顿次数 | The number of distinct qualifying playback interruptions after start-up. | 起播后符合测量条件的独立播放卡顿次数。 |
| Rebuffering duration / 累计卡顿时长 | The total duration of qualifying rebuffering intervals during the session. | 本会话中符合测量条件的各次卡顿持续时间之和。 |
| Dropped frames / 掉帧数 | The session's cumulative renderer-reported dropped frame count, subject to available measurement coverage. | 本会话中渲染器报告的累计掉帧数，取决于可获得的测量覆盖范围。 |

Start-up is confirmed Play to the first valid renderer-presented video frame, on a compatible monotonic clock, once per independent session, including a lawful paused first frame. READY, isPlaying, selected format or decoder initialisation do not substitute for first-frame evidence. Setup work is outside the interval. Reliably established no first frame by termination is Not started; missing occurrence/timing is Unknown, not zero. Pause, seek, switch or decoder recreation does not restart the timer. / 起播为正式确认播放至首个合法渲染器呈现视频帧的兼容单调时钟耗时，每独立会话一次，包括合法暂停首帧。READY、isPlaying、已选格式或解码器初始化不能替代首帧。设置工作不计入。可靠确定终止前未呈现首帧为未起播；发生或计时证据不足为未知，不是零。暂停、跳转、切换或解码器重建不重启计时。

Rebuffering requires actual post-start-up waiting during ordinary play intent, with sufficient continuity and causal evidence. Exclude initial waiting, deliberate pause, demonstrably necessary committed seek or manual selection waiting, background loading and suppression alone. Low buffer, no download, a generic player state or an underrun does not independently prove a stall. Ordinary ABR stalls and genuine independent waits during or after a switch still qualify. No arbitrary minimum, debounce or entire-operation exemption; ambiguous causality is preserved rather than automatically counted or excluded.

播放卡顿需要起播后正常播放意图下实际等待，且具有充分连续性及因果证据。排除初次等待、主动暂停、明确可归因于已提交跳转或手动选轨的必要等待、后台加载及单纯 suppression。低缓冲、无下载、一般播放器状态或 underrun 不独立证明卡顿。普通 ABR 卡顿及切换期间/之后真实独立卡顿仍可合格。不设任意最小值、去抖或整段操作免计；不明确原因保持不确定，不自动计入或排除。

Count distinct qualifying intervals once. A continuing stall is one event, even with repeated notifications or changed contributing transport causes. Duration sums original elapsed monotonic intervals; round only for display, to one decimal second. If a deliberate pause, committed seek or session termination closes an active stall before recovery, count to that boundary and mark Interrupted, not recovered. Count and duration coverage are independent; exact zero needs adequate applicable observation; before reliably established start-up both are Not applicable. Do not provide invented lower-bound rebuffering totals. A confirmed event can survive an Unknown aggregate.

独立合格区间只计一次。持续卡顿为同一事件，即使重复通知或传输原因变化。持续时间按原始单调时间区间累计，仅展示时舍入至一位小数秒。主动暂停、已提交跳转或会话终止在恢复前结束区间时，统计至相应边界并标记已中断，不假称恢复。次数与持续时间覆盖独立；精确零需要充分适用观测；可靠确定未起播时两者均不适用。不虚构卡顿总数下限。已确认事件可在总体未知时保留。

## 10. Events and outcome / 事件及结果

| Event / 事件 | Meaning / 含义 |
| --- | --- |
| Playback started / 开始播放 | First qualifying frame; 00:00 is a presentation convention / 首个合格帧，00:00 为展示约定 |
| Video quality changed / 视频质量变化 | Actual change of defined quality, not merely a different logical rendition or Pathway / 定义的视频质量实际变化，不仅是逻辑档位或 Pathway 变化 |
| Rebuffering / 播放卡顿 | One qualifying interval, updates in place, In progress when ongoing / 单个合格区间，原位更新，持续时正在卡顿 |
| Audio track changed / 音轨变化 | Actual logical track change / 实际逻辑音轨变化 |
| Audio format changed / 音频格式变化 | Actual input format change / 实际输入格式变化 |
| Audio output changed / 音频输出变化 | Actual evidenced output mode change / 有证据的实际输出模式变化 |
| Playback ended / 播放结束 | Only natural completion / 仅自然完成 |
| Playback error / 播放错误 | Only confirmed fatal failure, safe evidenced reason or Unknown / 仅确认致命失败，安全有证据原因或未知 |

Initial values establish a baseline, not change events. A request, repeated notification, temporary unknown or same-value recovery is not itself an event. A→Unknown→B requires sufficient actual transition and continuity evidence or establishes a new baseline. Actual track, input format and output mode changes are independent; one operation may produce several. Do not create events for every pause, seek, decoder initialisation, underrun, DNS or CDN change, recoverable error, request or metric update. Events order is newest actual occurrence first, not media position, callback receipt or guessed causality; stable ties do not invent time. Media position describes actual associated position, rebuffering retains its onset position. A seek can move position backwards without reordering actual occurrence. Missing time/position remains uncertain. Keep complete lawful events independent of visible four-card viewport; new arrivals do not steal established focus. No events recorded is not proof of absence under incomplete coverage.

初值建立基线而非变化事件。请求、重复通知、临时未知或相同数值恢复本身不是事件。A→未知→B 须有充分实际转变及连续性证据，否则建立新基线。实际音轨、输入格式及输出模式变化独立，一次操作可产生多个事件。每次暂停、跳转、解码器初始化、underrun、DNS/CDN 变化、可恢复错误、请求或指标刷新不新增事件。按实际发生最新优先，不按媒体位置、回调接收或猜测因果排序；确定性并列不虚构时间。媒体位置描述实际关联位置，卡顿保留开始位置。跳转可使位置后退，但不重排实际发生顺序。缺失时间/位置保留不确定。完整合格事件独立于四卡片视口，新事件不抢夺既有焦点。覆盖不足时无事件记录不证明没有事件。

| Outcome / 结果 | Meaning / 含义 |
| --- | --- |
| Completed / 已完成 | Natural completion, not proof of uninterrupted playback / 自然结束，不证明无卡顿 |
| Stopped / 已停止 | Deliberate end, including confirmed session before first frame / 主动结束，包括确认会话后首帧前 |
| Skipped to end / 已跳至结尾 | Actual end directly caused by committed end-point seek / 已提交终点跳转直接导致实际结束 |
| Failed / 播放失败 | Confirmed unrecoverable error / 已确认不可恢复错误 |
| Interrupted / 已中断 | Actual external lifecycle termination / 实际外部生命周期终止 |

One terminal result per session. Stopped, Skipped to end and Interrupted generate neither Playback ended nor Playback error. An endpoint seek preview or temporary recoverable failure is not a terminal result. No arbitrary near-end threshold. / 每会话唯一终止结果。已停止、已跳至结尾、已中断均不产生播放结束或播放错误事件。终点跳转预览及暂时可恢复故障不是终止结果，不设任意近结尾阈值。

## 11. Measurement cut-off and final report / 测量截止及最终报告

The first valid terminal decision locks the outcome and monotonic cut-off. During Finalising only reliably associated evidence occurring at or before cut-off may be organised; local final reads must demonstrably describe pre-cut-off coverage. No additional measurement, arbitrary wait for late evidence, or post-cut-off count. Incomplete segments at cut-off do not later qualify from post-cut-off completion. Sealed evidence is independent of the player, raw bodies and callbacks. Sealed accepts no new measurement. GeoIP has stricter cancellation and late-result rejection, and subsequent privacy validity removal is not a new measurement. / 首次有效终止决定锁定结果及单调时钟截止。终结处理中仅整理可靠关联且截止或之前发生的证据；必要本地最终读取须可证明描述截止前覆盖。不增加测量、任意等待迟到证据或截止后计数。截止时未完成分片不能因截止后完成而合格。封存证据独立于播放器、原始正文及回调，不接纳新测量。GeoIP 具有更严格取消和迟到拒绝规则，之后隐私有效性移除不是新测量。

Report start-up and rebuffering use the same underlying first-frame and interval facts as Events; final drop count uses the same qualifying disjoint counter coverage. Video and Audio show last lawful effective observations, not necessarily a simultaneous terminal state. Preserve valid partial fields and pre-first-frame evidence, never combine incompatible old/new identities. Last confirmed requested configuration differs from last observed effective media; an unfulfilled request is not a successful switch. Last effective bitrate context still requires three qualifying complete segments. No final speed/Buffer, session average video bitrate, peak/average download speed, total traffic, dropped frame percentage, CDN/quality time share, independent ABR count, Benchmark on-time rate or QoE score. Terminal actual position is not total watch time, completion or coverage. / 报告起播及卡顿使用与事件相同首帧及区间事实，最终掉帧采用相同合格不重叠计数覆盖。视频及音频显示最后合法生效观测，不一定是同时终止状态。保留有效部分字段及首帧前证据，不拼接不兼容新旧身份。最后确认请求不同于最后实际生效观测，未兑现请求不是成功切换。最后码率上下文仍需三个合格完整分片。不提供最终速率/缓冲、全会话平均视频码率、峰值/平均下载速率、总流量、掉帧百分比、CDN/画质时间占比、独立 ABR 次数、性能测试按时率或 QoE 评分。终止实际位置不是总观看时长、完成或覆盖率。

## 12. Constructed Playback examples / 播放人工示例

These examples explain formulas and state distinctions only. No observed Apple, CDN or device performance is asserted. / 以下仅解释公式及状态差异，不声称实际 Apple、CDN 或设备表现。

| Segment / 分片 | Size / 大小 | Media duration / 媒体时长 | Segment rate / 单独码率 |
| --- | ---: | ---: | ---: |
| A | 12 MB | 4 s | 24 Mbps |
| B | 20 MB | 5 s | 32 Mbps |
| C | 18 MB | 6 s | 24 Mbps |
| Total / 合计 | 50 MB | 15 s | 26.7 Mbps (weighted / 加权) |

8 × 50,000,000 / (15 × 1,000,000) = 26.7 Mbps. Here the arithmetic mean also happens to be 26.7. Change C to 30 MB: the correct result is 33.1 Mbps (62 MB / 15 s × 8), whilst the simple mean is 32.0. / 原示例加权及简单平均恰好同为 26.7；C 改为 30 MB 后加权 33.1 Mbps，简单平均 32.0，不能相互替代。

A valid window with 8 MB video plus 0.2 MB audio over 1.0 s gives 65.6 Mbps; over an actual 1.1 s it gives 59.6 Mbps. Without complete window coverage no exact rate is established. A burst may fill buffer, followed by valid zero-speed idle periods with smooth playback. This is not a simulated buffer algorithm. / 有效窗口内 8 MB 视频加 0.2 MB 音频，实际 1.0 秒为 65.6 Mbps，1.1 秒为 59.6 Mbps。没有完整覆盖不确定精确速率。突发下载可以增加缓冲，之后有效零速率空闲仍可流畅播放。这不是缓冲算法模拟。

Assume complete time and cause coverage: initial waiting 2.0 s, two ordinary stalls 1.5 and 0.8 s, and a separately proven necessary seek wait 2.0 s. Start-up = 2.0 s, rebuffering count = 2, duration = 2.3 s. The seek wait is excluded because of its evidence, not a two-second grace threshold. / 假设充分时间及因果覆盖：起播等待 2.0 秒，两次真实卡顿 1.5 与 0.8 秒，另有明确必要跳转等待 2.0 秒。起播 2.0 秒，卡顿 2 次，累计 2.3 秒。跳转等待排除基于因果证据，不是两秒免计阈值。

A currently effective 1080p SDR rendition has three complete samples giving 8.2 Mbps. Request 4K Dolby Vision: old actual identity and samples remain whilst still effective. On actual new identity, display Collecting data; after three qualifying new samples, e.g. 28.4 Mbps. Do not promise switching time or reuse old samples. / 当前 1080p SDR 实际生效，有三样本 8.2 Mbps；请求 4K 杜比视界后旧档位仍生效时保留旧观测；新身份实际生效后正在收集数据，三项新合格样本完成后例如 28.4 Mbps。不承诺切换时间或复用旧样本。

## 13. Network and CDN evidence / 网络及 CDN 证据

| Metric / 指标 | Short explanation (en-GB) | 简短解释 (zh-CN) |
| --- | --- | --- |
| DNS service / DNS 服务 | Confirmed DNS service and established associated resolution protocol and endpoint IP version. | 已确认 DNS 服务及能够确定的关联解析协议、端点 IP 版本。 |
| CDN provider / CDN 服务商 | Provider identified from available delivery evidence, with sufficiently supported location where available. | 根据可用交付证据识别的服务商及有充分证据支持的位置。 |
| Media connection / 媒体连接 | Observed media connection IP version, network type and remote peer address where known. | 已观测媒体连接 IP 版本、网络类型及能够确定的远端连接地址。 |
| Configured DNS addresses / 已配置 DNS 地址 | Addresses reported in selected network configuration. | 所选网络配置报告的 DNS 地址。 |
| Local IP address / 本地 IP 地址 | Address assigned to the selected local network interface. | 分配至所选本地网络接口的地址。 |
| Private DNS / 专用 DNS | Android-reported configuration and status, where available. | Android 报告的配置及状态，以可用信息为准。 |
| VPN status / VPN 状态 | VPN information exposed to Presto by Android. | Android 向 Presto 提供的 VPN 信息。 |
| CDN location / CDN 位置 | A location supported by native CDN evidence or eligible online IP location estimate. | CDN 原生证据支持的位置或合格在线 IP 位置估计。 |

The qualifying Network observation is the actual associated Exchange's first reliably confirmed positive effective video-media body receipt, selected by reliable occurrence order. Includes qualifying full/partial delivery, retried or resumed actual exchanges, video-containing mixed media, prefetch and CDN cache hits. Excludes audio-only, manifest, init, local cache, no-body failures, redirects without valid video body and ambiguous roles/associations. Headers, request start and load completion alone do not qualify; later cancellation does not erase lawful earlier delivery. Later body reads of the same Exchange do not move its first occurrence. If latest occurrence cannot be uniquely established, preserve unknown rather than arbitrary arrival or address ordering. Ordinary display publication is at most once per second; background evidence is not limited by that cadence. / Network 合格观测为实际关联 Exchange 首个可靠确认正数有效视频正文接收，按可靠发生顺序选择。包含合格完整/部分交付、实际重试/续传、含视频混合媒体、预下载及 CDN 缓存命中；排除仅音频、清单、初始化、本地缓存、无正文失败、无有效视频正文重定向及歧义角色/关联。响应头、请求开始或加载完成本身不合格；之后取消不抹去合法早期交付。同一 Exchange 之后正文接收不改变首个发生时刻。不能确定唯一最新时保留未知，不按任意接收或地址顺序选取。普通展示至多每秒一次，后台证据不受该节奏限制。

Related DNS, provider, location and peer are published together for the same qualifying observation. New B with known peer but unknown provider must not borrow A's provider/location. Confirmed session DNS service is distinct from successful associated resolution evidence. TCP fallback is displayed as TCP only when correctly associated; reuse retains the original connection's lawful DNS provenance, not a later same-address lookup. Current network DNS / System resolver does not claim recursive server, actual wire protocol, cache hit or egress. Bootstrap is not media resolution. Actual socket IP family, evidenced network type and full numeric peer are separate from DNS candidates and selected network. Proxy/VPN attribution requires associated evidence; the observed socket peer may not be the CDN backend. Do not infer complete upstream path. Idle retains the latest valid observation, not necessarily an open socket. New session clears it.

同一合格观测的关联 DNS、服务商、位置及对端一起发布。新 B 对端已知而服务商未知时不得借用旧 A 服务商或地点。确认会话 DNS 服务不同于成功关联解析证据。TCP 回退正确关联时显示 TCP；复用连接保留自身合法原始解析关联，不借用后来相同 IP 查询。当前网络 DNS/系统解析器不声称递归服务器、线路协议、缓存命中或出口。引导不是媒体解析。实际套接字地址族、有证据网络类型及完整数字对端与 DNS 候选、所选网络不同。代理/VPN 标识须关联证据，实际套接字对端不一定是 CDN 后端，不推断完整上游路径。空闲保留最新有效观测，不一定连接打开；新会话清除。

CDN provider uses passive associated final delivery hostname, DNS and response evidence and actual peer. Missing auxiliary facts are allowed; reasonably supported Low/Medium/High Apple, Fastly or Akamai may be displayed, Unknown/Conflicting remains Unknown. Confidence is qualitative, not a probability. Pathway, ASN, operator, registration or GeoIP alone cannot identify the provider. Do not infer infrastructure ownership. No extra DNS/HTTP/ASN/RDAP/BGP requests for passive attribution. / CDN 服务商使用被动关联最终交付主机名、DNS/响应证据及实际对端。辅助信息缺失允许；有合理支持的 Low/Medium/High Apple、Fastly、Akamai 可展示，Unknown/Conflicting 保持未知。可信度为定性而非概率。Pathway、ASN、运营商、注册或 GeoIP 本身不确定服务商，不推断所有权。被动归属不追加 DNS/HTTP/ASN/RDAP/BGP 请求。

Location is independent. Trustworthy role-qualified native delivery POP and applicable offline mappings take precedence. Cache shield, intermediate/historical cache labels and ambiguous hops do not establish actual delivery POP. A native label is not independently verified physical location. Credible unresolved native conflict remains Location unknown; no GeoIP masking. When reliable native location is absent, only an eligible actual public CDN peer with consent and applicable demand during an active foreground Playback session can receive/reuse a lawful estimate. Country/region only is valid where supported. Known Anycast, proxy/Fake-IP, private/loopback/special or missing actual peer excludes lookup; unknown Anycast is not proof of non-Anycast. A proxy indication from the service suppresses location; negative/missing proxy evidence is not proof of direct route. GeoIP cannot establish provider. No request on expiry, reconsent, HUD, report or historical access alone. Current estimates must remain correctly associated, consent-valid and fresh; termination cancels pending lookup and rejects post-terminal results. No automatic refresh, retry or historical backfill is introduced. / 位置独立判断。可靠且交付角色明确的原生 POP 及适用离线映射优先。Shield、中间/历史缓存标签及歧义跳点不能确定实际交付 POP；原生标签不是物理位置独立验证。可信原生冲突未解为位置未知，不以 GeoIP 掩盖。缺少可靠原生位置时，只有具备授权及前台活动播放会话中适用需求的合格实际 CDN 公网对端才能获得或复用合法估计。仅国家/地区有证据时也可展示。已知 Anycast、代理/Fake-IP、私有/回环/特殊地址或缺少实际对端时排除；Anycast 未知不证明非 Anycast。服务返回代理证据时抑制位置；代理否定或缺失不证明直接路径。GeoIP 不识别服务商。过期、重新授权、HUD、报告或历史访问本身不触发请求。当前估计须关联正确、授权有效且未过期；终止取消待返回查询，拒绝终止后结果。不新增自动刷新、重试或历史补全。

**Examples / 示例:** An IPv4 resolver at documentation-only `192.0.2.53` returns an AAAA record for `2001:db8::10`; actual eligible IPv6 media connection can coexist with UDP · IPv4 DNS. These reserved addresses are illustrations, not eligible live targets. / 文档保留地址 `192.0.2.53` 的 IPv4 解析器返回 `2001:db8::10` AAAA；实际合格 IPv6 媒体连接可与 UDP · IPv4 DNS 并存。这些地址仅示意，不是合格真实目标。


## 14. Reports, location and persistence / 报告、位置及持久化

Current report may include a lawful estimate acquired before termination and still valid. Persistent report excludes third-party estimates, response data, derived copies and cache references. Distinct eligible provider/location combinations appear in first valid observation order, same pairs merged, differing pairs retained, independent unknowns preserved. An improved attribution refines the same observation, not a fictitious new delivery. Privacy removal or persistent projection re-deduplicates and orders remaining combinations without erasing independent delivery facts or masking native conflicts. DNS and media connection retain last valid associated observation; no complete IP history, traffic/time share or ranking. Historical summary and report share persistent evidence, are completely offline, and cannot query, refresh, read a GeoIP cache to supplement, reattribute or offer consent entry. Deleting history does not revoke consent or clear cache; reconsent does not revive old estimates. / 当前报告可含终止前合法获得且仍有效估计。持久化报告排除第三方估计、响应、衍生副本及缓存引用。不同合格服务商/位置组合按首次有效观测顺序展示，相同合并、不同保留、独立未知保留。更准确归因更新同一观测，不制造交付。隐私移除或持久化投影重新去重排序，不抹去独立交付事实或掩盖原生冲突。DNS 及媒体连接保留最后有效关联观测，不提供完整 IP 历史、流量/时间比例或排名。历史摘要与报告共享持久化事实，完全离线，不查询、刷新、读 GeoIP 缓存补全、重新归因或提供授权入口。删除历史不撤回授权或清空缓存，重新授权不复活旧估计。

| Constructed observation / 人工观测 | Current report, valid consent and estimate / 当前报告 | Historical report / 历史报告 |
| --- | --- | --- |
| Fastly, native POP / 原生 | Tokyo, Japan | Tokyo, Japan |
| Apple, online estimate / 在线估计 | Singapore | Location unknown / 位置未知 |
| Akamai, unknown / 未知 | Location unknown / 位置未知 | Location unknown / 位置未知 |

All provider and location combinations are illustrative. Expiry or withdrawal removes the Singapore estimate from the current report as well, preserves native Tokyo and independent provider evidence; no historical record rewrite is required. The explanation of source does not introduce a badge on the approved Network UI. / 地点与归因组合均为示意。过期或撤回后当前报告也移除新加坡估计，保留东京原生位置及独立归属，无须重写历史。来源说明不要求正式 Network UI 新增徽章。

| Local format / 本地格式 | Independent version / 独立版本 | Purpose / 用途 |
| --- | --- | --- |
| Measurement plan / 测量计划 | Schema 1 | Configuration, not observations / 配置，不是观测 |
| Portable benchmark report / 可移植性能测试报告 | Schema 3 | Full measurement evidence / 完整测量证据 |
| Redacted diagnostic report / 脱敏诊断报告 | Schema 1 | Android benchmark export / Android 性能测试导出 |
| Persistent Playback Report / 持久化播放报告 | Schema 1 | Internal local history, not an export protocol / 内部本地历史，不是导出协议 |

Schema numbers are independent; equal numbers do not establish interoperability. Canonical interchange is UTF-8 JSON for the applicable benchmark/plan contracts. Redacted export removes specified private source and network identifiers but retains DNS addresses including possible local addresses, public CDN peer addresses and exact measurement times. Full report may contain private network evidence, but excludes the private Ordinary retest configuration. Saved Playback reports use a privacy-limited projection, not wholesale serialisation of a live object. They are never exported by Presto. / Schema 编号独立，相同编号不代表互操作。适用性能测试及计划契约以 UTF-8 JSON 为规范交换格式。脱敏导出移除指定私有源地址及网络标识，但保留 DNS 地址（可能局域网地址）、CDN 公网地址及精确测量时间。完整报告可能含私有网络证据，但排除普通私有重新测试配置。保存播放报告采用隐私受限投影，不整体序列化活动对象。Presto 不提供其导出。

## 15. Measurement states and units / 测量状态与单位

| en-GB | zh-CN | Interpretation / 含义 |
| --- | --- | --- |
| Valid zero | 有效零值 | Applicable measurement with sufficient zero evidence / 适用且证据充分的实测零 |
| Preparing | 准备中 | Applicable preparation in progress / 正在适用准备 |
| Collecting data | 正在收集数据 | Known context, qualifying samples still needed / 上下文已知，仍需合格样本 |
| Waiting for data | 等待数据 | No valid window yet or associated request awaiting body / 尚无有效窗口或相关请求等待正文 |
| No download activity | 无下载活动 | No applicable download activity; a valid empty window can be zero / 无适用活动，有效空窗可以为零 |
| Unknown | 未知 | Evidence does not establish reliable value / 证据不能确定可靠值 |
| Unavailable | 不可用 | Required observation or capability unavailable / 所需观测或能力不可用 |
| Insufficient data | 数据不足 | Final known applicable sample context lacks required samples / 最终已知适用上下文样本不足 |
| Not started | 未起播 | Reliably established absence of first frame / 可靠确定未呈现首帧 |
| Not applicable | 不适用 | Metric does not apply, e.g. rebuffering before start-up / 指标不适用，例如可靠未起播的卡顿 |
| Last observed | 最后观测值 | Retained applicable observation, not a present-state claim / 保留适用观测而非当前状态断言 |
| Interrupted | 已中断 | Interval closed without recovery or applicable external terminal outcome / 未恢复而结束的区间或适用外部终止结果 |
| Location unknown | 位置未知 | Location not established under evidence/privacy rules / 无法按证据及隐私规则确定位置 |
| Awaiting media data | 等待媒体数据 | No qualifying media delivery observation yet / 尚无合格媒体交付观测 |
| Provisional | 暂定 | Quick or applicable Standard limited coverage / 快速或标准有限覆盖 |
| Unranked | 未排名 | Insufficient qualifying rank evidence, not zero / 无充分排名证据，不是零 |
| At least 4 frames | 至少 4 帧 | Example reliable final drop lower bound, not exact count / 可靠最终掉帧下限示例，非精确值 |

States are per-field; no new global mutually exclusive enum. Preserve raw precision and round only for presentation. / 状态按字段使用，不新增全局互斥枚举。保留原始精度，仅展示时舍入。

| Quantity / 量 | Unit and presentation / 单位及展示 |
| --- | --- |
| DNS latency / DNS 耗时 | ms / 毫秒 |
| Benchmark ratios / 性能测试耗时比 | Dimensionless / 无量纲 |
| Goodput, video bitrate, live Download speed, declared bandwidth / 有效吞吐率、视频码率、实时下载速率、声明带宽 | SI Mbps; Playback one decimal / 十进制 Mbps，播放一位小数 |
| Audio bitrate / 音频码率 | decimal kbps, integer / 十进制 kbps，整数 |
| Buffer, start-up, rebuffering duration / 缓冲、起播、累计卡顿 | seconds, one decimal / 秒，一位小数 |
| Counts / 次数及帧数 | integers, subject to evidence / 整数，受证据约束 |
| Resolution / 分辨率 | pixels / 像素 |
| Frame rate / 帧率 | reported fps / 报告 fps |
| Audio input sample rate / 音频输入采样率 | reported kHz / 报告 kHz |
| Body usage / 正文用量 | bytes internally; TV decimal presentation / 内部字节，电视十进制展示 |

## 16. Cross-mode interpretation / 跨模式理解

| Aspect / 项目 | Benchmark / 性能测试 | Playback / 播放 |
| --- | --- | --- |
| Purpose / 用途 | Controlled delivery comparison / 受控交付比较 | Actual session diagnostics / 实际会话诊断 |
| Download speed / 下载速率 | Median end-to-end goodput of qualifying successful transfers / 合格成功传输端到端有效吞吐率中位数 | Actual eligible network body receipt over recent valid one-second window / 最近有效一秒合格网络正文速率 |
| Deadline / 期限 | Complete segment duration / 完整分片时长 | No Benchmark on-time rate / 不计算性能测试按时率 |
| Segment bitrate / 分片码率 | Not a core ranking metric / 非核心排名指标 | Three qualifying complete distinct samples / 三个合格完整独立样本 |
| Rebuffering and drops / 卡顿及掉帧 | Not measured directly / 不直接测量 | Actual qualified waiting and renderer evidence / 实际合格等待及渲染器证据 |
| DNS ranking / DNS 排名 | Applicable comparable groups/families / 适用可比较组/地址族 | None / 无 |
| Collection / 采集 | Scheduled active requests / 主动安排请求 | Passive session observation, optional GeoIP separate / 会话被动观测，可选 GeoIP 独立 |

The same Download speed label does not imply the same statistic. High speed cannot guarantee smooth playback, high bitrate cannot prove better perceptual quality, zero rebuffering does not prove zero drops, and an observed CDN location is not a route performance ranking. / 相同下载速率标签不意味着相同统计量。高下载速率不保证流畅，高码率不证明主观质量更好，零卡顿不证明零掉帧，观测 CDN 位置不是路径性能排名。
