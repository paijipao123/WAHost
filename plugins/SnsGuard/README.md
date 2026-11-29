# 朋友圈守护（WeBox 附带插件）

生态格式 BeanShell 插件，演示如何只用 WeBox 宿主的插件 API 实现「朋友圈防删除 + 增强」。本体不内置该功能，防删除就是这个插件（归档与感知是宿主通用能力，展示与提醒在本插件）。

## 安装

把整个 `SnsGuard` 文件夹拷到手机的 `/storage/emulated/0/WeBox/plugins/` 下，重启微信（或在微信「设置 → WeBox 插件管理」里启用）。

## 工作原理

1. 宿主 `WeChatSnsGuard` hook WCDB 的 `delete`/`execSQL`/`update`：朋友圈动态走真 DELETE（旧 WeChatKit 按 8.0.71 dex 核实），评论有存储层硬删与 `commentflag` bit 0 软删两条路（WeKit `AntiMomentCommentsDelete` 实证）。宿主在删除执行前把待删整行抓下来，存进宿主归档 `files/WeBox/sns_deleted_archive.json`（BLOB 以 Base64 原样保存），再经 `onSnsDelete` / `onSnsCommentDelete` 回调通知插件；
2. 本插件收到回调后打日志并 toast（带作者名）；整页界面列出全部已删除动态，点条目看详情（正文由宿主 `getSnsDetail` 从 TimeLineObject protobuf 解出，媒体地址由 `getSnsMediaList` 解出）；
3. 详情里可一键下载媒体到插件目录 `sns_media/<snsId>/`，也可「转发这条」：图文类先下载图片再走宿主朋友圈发布 API 复刻一条，视频类只转文案；
4. 小面板里有归档开关（宿主开关 `setSnsArchiveEnabled`）、提醒开关（本插件 `config.prop` 的 `toastOn`）、打开归档页与清空归档。

## 红线

不做自动点赞、不做自动评论——不做自动化社交互动。
