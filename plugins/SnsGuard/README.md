# 朋友圈守护（WeBox 附带插件）

生态格式 BeanShell 插件，演示如何只用 WeBox 宿主的插件 API 实现「WA 式朋友圈增强：全量缓存 + 防删除」。本体不内置该功能，朋友圈增强就是这个插件（缓存与删除感知是宿主通用能力，展示与提醒在本插件）。

## 安装

把整个 `SnsGuard` 文件夹拷到手机的 `/storage/emulated/0/WeBox/plugins/` 下，重启微信（或在微信「设置 → WeBox 插件管理」里启用）。

## 工作原理

1. 宿主 `WeChatSnsGuard` hook WCDB 的 `insert`/`replace`/`update`/`delete`/`execSQL`，只认朋友圈库（SnsMicroMsg.db）的 `SnsInfo`/`SnsComment` 两张表：
   - **全量缓存**（WA 的那种）：帖子/评论每次写入本地，宿主就从 ContentValues 组装整行快照存进宿主缓存 `files/WeBox/sns_cache.json`（BLOB 以 Base64 原样保存；内存态 + 防抖落盘，不逐条写文件）。上限帖子 2000 条 / 评论 3000 条，超限先丢未删的最旧——已删除条目优先保留；
   - **防删除**：动态走真 DELETE（旧 WeChatKit 按 8.0.71 dex 核实），评论有存储层硬删与 `commentflag` bit 0 软删两条路（WeKit `AntiMomentCommentsDelete` 实证）。宿主在删除执行前把待删整行抓下来，给缓存里对应条目打 `deleted` 标记（缓存里没有的以已删除状态直接插入），再经 `onSnsDelete` / `onSnsCommentDelete` 回调通知插件；
2. 本插件收到回调后打日志并 toast（带作者名，提示「缓存里还在」）；整页界面是「朋友圈缓存」时间线：全部缓存帖新→旧排列，删掉的带红色「已删除」标记，顶部显示缓存总数/已删除数。点条目看详情（正文由宿主 `getSnsDetail` 从 TimeLineObject protobuf 解出，媒体地址由 `getSnsMediaList` 解出，被删的评论也在详情里）；
3. 详情里可一键下载媒体到插件目录 `sns_media/<snsId>/`，也可「转发这条」：图文类先下载图片再走宿主朋友圈发布 API 复刻一条，视频类只转文案；
4. 小面板里有缓存开关（宿主开关 `setSnsArchiveEnabled`，关了既不缓存也不归档、删除回调照常）、提醒开关（本插件 `config.prop` 的 `toastOn`）、打开缓存页、清空已删除（只清带标记的）、清空缓存（全清）。

第十一批的旧归档文件 `sns_deleted_archive.json` 会在首次启动时自动并入缓存（改名 `.migrated`），历史已删除记录不丢。

## 红线

不做自动点赞、不做自动评论——不做自动化社交互动。
