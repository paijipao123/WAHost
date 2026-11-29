# WeBox 插件开发文档(总结)

模块本体是纯插件宿主,零功能;一切功能都是 BeanShell 插件。
脚本引擎为 Android 可用的 BeanShell(带 dex 桥,可在脚本里定义类)。

## 1. 插件结构

一个插件 = 一个文件夹,打包成 zip 导入(zip 内只有一层文件夹):

```
插件ID/
  info.prop    # 元信息
  main.java    # 全部逻辑
  config.prop  # 运行时自动生成,存配置(getString/putString 等)
```

info.prop:

```
name = 插件显示名
author = 作者
version = 1.0.0
updateTime = 20261129
```

文件夹名就是插件 ID(唯一)。插件放在微信私有目录
`files/WeBox/plugins/`(导入由管理页完成,不用手动放)。

## 2. 生命周期与回调

在 main.java 里定义同名函数即可,宿主在对应时机调用:

| 回调 | 时机 / 参数 |
|---|---|
| `onLoad()` | 插件加载完成 |
| `onUnload()` | 插件卸载 |
| `openSettings()` | 用户点管理页的「设置」。**只有源码里真建了面板(Dialog/setContentView 等)才显示设置按钮**——宿主在扫描期解析源码判定,只弹 toast 的不算 |
| `onHandleMsg(msgInfoBean)` | 收到消息 |
| `onRecvRedPacket(bean)` | 收到红包(RedPacketBean) |
| `onRecvPayMsg(bean)` | 收到转账/支付消息(PayMsgBean) |
| `onMemberChange(chatroomId, wxid, type)` | 群成员变动 |
| `onNewFriend(...)` | 新好友 |
| `onClickSendBtn(text)` | 用户点发送按钮,返回 true 可拦截 |
| `onBindChatItem(view, msgInfoBean)` | 聊天气泡 View 绑定时(主线程,回调里别干重活) |
| `onBindConversationItem(view, conversationBean)` | 主页会话列表行绑定时(第九批 G,主线程轻量,见 §4 界面美化回调) |
| `onProfilePage(view)` | 「我」页根视图创建完成时(第九批 G) |
| `onCreatePage()` / `buildPage(container)` | 插件整页界面(第九批 H):双模式分流见 §4 插件整页界面;面板里可调 `openMyPage()` 跳整页 |
| `onCreateChatItemMenu(...)` / `onCreateConversationItemMenu(...)` / `onCreateHomePopMenu(...)` | 长按菜单注入,配合 `addChatItemMenuItem` 等 |
| `onPluginBroadcast(fromId, action, data)` | 收到其他插件的广播(第十批,见 §4 宿主协作) |
| `onClipboardChange(text)` | 剪贴板内容变化(第十批,系统事件) |
| `onScreenOn()` / `onScreenOff()` | 屏幕点亮 / 熄灭(第十批) |
| `onNetworkChange(type)` | 网络类型变化:"wifi"/"mobile"/"none"/"other"(第十批) |
| `onBatteryChange(level, isCharging)` | 电量百分比或充电态变化(第十批) |
| `onSnsDelete(snsId, snapshot)` | 一条朋友圈被删除(第十一批):snapshot 是删除瞬间的整行 Map(口径同 getSnsList,多 deleted/deletedAt),该条已同时进宿主缓存并打上已删除标记(第十二批) |
| `onSnsCommentDelete(snsId, snapshot)` | 一条朋友圈评论被删除(第十一批):snapshot 多 contentText(从 curActionBuf 解出的评论文本),同样进缓存打标记 |

## 3. 配置存储

按插件隔离,存在插件自己的 config.prop,重启不丢:

`getString/putString`、`getInt/putInt`、`getLong/putLong`、
`getFloat/putFloat`、`getBoolean/putBoolean`、`getStringSet/putStringSet`

## 4. API 清单(宿主桥,脚本里直接调用)

### 联系人 / 群

`getFriendList` `getGroupList` `getGroupMemberList(chatroomId)`
`getDisplayName(wxid[, chatroomId])` `getFriendName` `getFriendNickName`
`getFriendRemarkName` `getFriendDisplayName` `getAvatarUrl(wxid)`
`getFriendInfo(wxid)` `searchContact(keyword)` `getContactCount`
`getBlackList` `getNewFriendList` `verifyUser`
`getContactLabelList` `getContactByLabelId` `getContactByLabelName`
`modifyContactLabelList` `modifyContactLabelListNames`
`getGroupMemberCount` `addChatroomMemberOne/List`
`delChatroomMemberOne/List` `inviteChatroomMemberOne/List`
`getLoginWxid` `getLoginAlias` `getSelfInfo`
`getContactInfo(wxid)`(第九批:单个联系人全字段打包 Map——
wxid/alias/nickname/remark/pyInitial/quanPin/encryptUsername/
type/verifyFlag/labelIds/avatarUrl/avatarUrlBig,查不到返回 null)
`getChatroomInfo(chatroomId)`(第九批:群详情打包 Map——
roomId/name/owner/memberCount/notice/noticeEditor/noticeTime,
查不到返回 null)

### 发送(全部异步,宿主在发送线程执行;返回 true = 已提交,不代表已送达)

`sendText(talker, text)` —— 文本内 `[AtWx=wxid]` 可 @ 人
`sendImage` `sendImageWithAppId` `sendVideo` `sendVoice` `sendEmoji`
`sendLocation` `sendLocationJson` `sendQuoteMsg` `revokeMsg`
`sendShareCard` `sendMediaMsg` `sendXmlMsg` `sendCipherMsg`
`sendNoteMsg` `sendAppBrandMsg` `sendPat` `insertSystemMsg`

### 分享 / 朋友圈

`shareText` `shareWebpage` `shareMusic` `shareMusicVideo`
`shareVideo` `shareFile` `shareMiniProgram`
`uploadText` `uploadTextJson` `uploadTextAndPicList(Json)`

### 消息查询

`queryHistoryMsg` `getMessageById` `getMessageBySvrId`

### 会话 / 聊天页

`getConversationList` `getTopConversations` `searchConversation`
`deleteConversation` `setConversationTop` `setConversationDnd`
`isConversationTop` `isConversationDnd` `getUnreadCount`
`getTotalUnreadCount` `markConversationRead` `markAllConversationsRead`
`getChatInfo` `getCurrentTalker` `getCurrentChatInfo` `getChatTitle`
`getInputText` `setInputText` `sendInputContent` `clickSendButton`
`isInChat` `getTargetTalker`

### 页面打开 / 当前 UI

`openChat` `openChatroomInfo` `openContactInfo` `openContactSettings`
`openSelfInfo` `openMyQrCode` `openAddressBook` `openAddFriends`
`openMoments` `openUserMoments` `openSnsPost` `openMomentsMsg`
`openFavorites` `openFinder` `openShopping` `openScan`
`openWeChatSettings` `openActivity` `openUrl`
`switchToTab` `switchToTabIndex` `getCurrentPage`
`getCurrentActivityName` `isForeground` `showKeyboard` `hideKeyboard`

### 对话框 / 菜单

`showDialog` `showConfirmDialog` `showInputDialog`(优先微信 MMAlert,定位不到时回退系统框)
`addChatItemMenuItem` `addConversationItemMenuItem` `addHomePopMenuItem`
`collectMenuItem`

### 红包 / 支付

`getRedPacketInfo(...)` `openRedPacket(...)`(只打开领取页,要用户自己点拆,**有风控风险**)

### 网络 / 下载

`httpGet` `httpPost` `httpRequest` `httpRequestBlocking`
`httpDownload` `download`(注意:`downloadImg` 原图直下未实现,为永久桩)

### 系统工具

`showToast` / `toast` `getClipboardText` `setClipboardText` `vibrate`
`saveImageToGallery` `getDeviceModel` `getAndroidVersion`
`getWeChatVersionName` `uploadDeviceStep` `delay`
第九批(标准 Android API):`getBatteryLevel()`(电量 0..100,失败 -1)
`isCharging()` `getNetworkType()`("wifi"/"mobile"/"none"/"other")
`isScreenOn()` `restartWeChat()`(挂拉起闹钟后杀进程重启微信,
只应在主进程调用) `openAppDetailSettings()`(打开微信的系统应用详情页)
`isNightMode()`(第九批 G 配套:宿主当前是否夜间模式,给整页
界面/面板配色用)

### 朋友圈本地查询(第九批)

`getSnsList(limit)` / `getSnsById(snsId)`:查 SnsInfo 表,返回 Map
(snsId/userName/createTime/type/sourceType/content)。
注意:①朋友圈在独立的 SNS 库,句柄靠宿主截获 SnsInfo 写事件的
连接——本进程还没写过朋友圈表时返回空/null,先打开一次朋友圈;
②`createTime` 是**秒**;③`content` 列在当前微信存的是
TimeLineObject 的 protobuf 字节,**不是 XML**,返回的是其 UTF-8
解码串(文本/链接片段可读,非结构化内容)。

### 插件文件(第九批)

`getPluginDir()` 本插件目录绝对路径
`readPluginFile(name)` / `writePluginFile(name, text)`:读写插件
**自己目录内**的文本文件(UTF-8);路径经宿主 canonical 越界校验,
`../` 逃逸一律拒绝(读返回空串、写返回 false)。

### 开放 SQL(第十批,只读逃生舱)

`querySql(sql)` / `querySql(sql, argsList)`:在微信主库上直接跑
只读查询,返回行列表(每行是列名→值的 Map,最多 1000 行)。
`querySnsSql(...)`:同上,查朋友圈独立库(SNS 连接未捕获时返回
空列表)。硬校验:只许 `SELECT`/`WITH` 开头、禁分号多语句、禁
INSERT/UPDATE/DELETE/DROP/PRAGMA 等写与管理关键字;参数走
`?` 占位符绑定(argsList 逐项 toString),别拼字符串。主打开放性:
宿主没封装成 API 的表/列组合都能自己查。

### 联系人扩展(第十批,只读)

`contactExists(wxid)` `getContactType(wxid)`(rcontact.type 原值,
查不到 -1) `isFriend(wxid)` `isBlacklisted(wxid)` `getAlias(wxid)`
(对方微信号) `getWxidByAlias(alias)` `getWxidByNickname(nickname)`
`getContactLabelNames(wxid)`(标签名列表) `getLabelMemberCount(labelId)`
`getGroupCount()` `getOfficialCount()` `getGroupOwner(roomId)`
`isGroupOwner(roomId, wxid)` `getGroupsOfMember(wxid)`(对方所在群 id 列表)
`getCommonGroups(wxid)`(与对方的共同群) `getGroupMemberDisplayNames(roomId)`
(wxid→群内显示名 Map) `searchGroups(keyword)`(GroupInfo 列表)
`getFriendRequestCount()`(新朋友待处理数)

### 消息只读查询(第十批)

`countMessages(talker)` `countAllMessages()`(整表计数,大库慢)
`countMessagesByType(talker, type)` `countMessagesToday()`
`searchMessages(keyword, limit)`(全局) `searchMessagesInTalker(talker, keyword, limit)`
`getMessagesByType(talker, type, limit)` `getMessagesBetween(talker, startMs, endMs, limit)`
(毫秒时间段,端点 <=0 不限) `getLatestMessage(talker)`
`getMessagesAfter(talker, msgId, limit)`(增量拉取,正序)
`getImageMessages` / `getVideoMessages` / `getVoiceMessages` /
`getSystemMessages(talker, limit)`(type 分别为 3/43/34/10000)
`getMsgImgPath(msgId)`(图片/视频消息的本地文件相对路径)。
返回值均为 MsgInfoBean(列表),口径同 `queryHistoryMsg`。

### 朋友圈扩展(第十批,只读,SNS 独立库)

`getSnsListByUser(userName, limit)` `getSnsCount()` `getSnsCountByUser(userName)`
`getSnsCommentCount(snsId)` `getSnsComments(snsId, limit)`(Map 列表)
`getSnsAuthorList(limit)`(发过朋友圈的作者 userName 列表)
`getSnsSince(sinceSec, limit)`(某秒级时间戳之后的朋友圈)。
SNS 库的前置条件同第九批:getSnsList 一节的说明。

### 会话状态扩展(第十批,只读)

`getMuteUnreadTotal()`(免打扰会话的未读总数) `getUnreadConversationCount()`
(有未读的会话数) `getTotalConversationCount()` `getAtMeConversationList()`
(有 @我 的会话 talker 列表) `getConversationLastTime(talker)`
(最后消息时间,毫秒) `getDndConversationList()`(免打扰会话列表)

### 系统 / 进程扩展 + Intent 逃生舱(第十批)

`getScreenWidthPx()` `getScreenHeightPx()` `getScreenDensity()`
`getScreenDpi()` `getLocaleLanguage()`(如 zh-CN) `getTimeZoneId()`
`isPackageInstalled(pkg)` `getWeChatVersionCode()`
`getTotalMemoryBytes()` `getAvailableMemoryBytes()`
`getStorageTotalBytes()` `getStorageFreeBytes()`(微信 data 分区)
`getBatteryTemperature()`(℃) `getBatteryVoltage()`(mV)
`getUptimeMillis()`(开机至今毫秒) `getProcessName()` `isMainProcess()`
`getMyPid()` `getModuleVersion()`(模块版本,当前 "1.0.0")
逃生舱:`startActivity(className)` / `startActivity(className, extrasMap)`
按全类名在微信内启动任意 Activity;`sendIntent(action)` /
`sendIntent(action, dataUri)` / `sendIntent(action, dataUri, extrasMap)`
发任意 Intent;`openScheme(uri)` 打开任意 scheme(weixin://、tel:、
geo: 等,比 openUrl 放行范围更大)。目标不存在/被拒返回 false。

### 工具箱(第十批,纯本地工具)

哈希:`fileMd5` `fileSha1` `fileSha256` `textMd5` `textSha1` `textSha256`
(小写 hex)。编解码:`base64Encode` `base64Decode` `base64EncodeFile`
(>32MB 拒绝) `urlEncode` `urlDecode`。压缩包:`zipFiles(pathList, zipPath)`
(条目名只取文件名) `unzipFile(zipPath, destDir)`(带 zip-slip 越界
校验,越界条目整体拒绝)。图片:`getImageSize(path)` 返回
{width, height} Map(只解码边界) `compressImage(src, dst, quality)`
(转 JPEG)。文件 IO:`readTextFile` `writeTextFile` `appendTextFile`
`fileExists` `isFile` `isDirectory` `getFileSize`(非文件 -1)
`getFileLastModified` `deleteFile` `listDir`(条目名列表) `copyFile`
`moveFile` `createDirs` `getFileName` `getFileExtension`——任意路径
可用(不像 readPluginFile 限自己目录),自己把关别误删微信数据。
JSON:`parseJson(text)`(对象→Map,嵌套递归,失败空 Map) `toJson(value)`
(Map/List/标量→JSON 文本)。时间杂项:`formatTime(millis)` /
`formatTime(millis, pattern)`(SimpleDateFormat) `randomUUID()`
`getCurrentTimeMillis()`。

### 宿主协作(第十批)

共享 KV(全体插件共用一张进程内表,传状态用;私有配置仍走
getString/putString):`setSharedValue(key, value)`(value 为 null
即删除) `getSharedValue(key)` `removeSharedValue(key)`
`getSharedKeys()` `clearSharedValues()`。
插件间广播:`broadcastToPlugins(action, data)`——除自己外所有
已加载插件收到 `onPluginBroadcast(fromId, action, data)` 回调。
跨插件调用:`callPluginMethod(pluginId, "方法名", args)`,args 可传
List/数组/单值/null,返回目标方法的返回值;目标未加载/方法不
存在返回 null。注意它走目标插件的分发锁,别在自己的分发回调里
绕圈互调(会串行阻塞)。
自管理:`unloadSelf()` 卸载自己;`openPluginSettings()` 打开自己
的设置(等价管理页点本插件「设置」,双模式分流同 §4 整页界面)。
身份判断(纯计算):`isChatroom(wxid)` `isOfficialAccount(wxid)`
`isSelfWxid(wxid)`。
系统事件回调(宿主监听后分发,插件按需定义,见 §2 回调表):
`onClipboardChange` / `onScreenOn` / `onScreenOff` /
`onNetworkChange` / `onBatteryChange`——网络与电量做了去重,
值不变不重复触发。

> 第十批合计新增 **120** 个桥函数(ApiBridge public 函数口径,
> 含 querySql/formatTime 等同名重载;PRELUDE 均有同名包装)。
> 桥函数总数由 212 增至 332。

### 朋友圈防删除归档 + 媒体解析(第十一批)

宿主在朋友圈动态/评论被删的瞬间把整行抓进宿主归档
(`files/WeBox/sns_deleted_archive.json`,与插件目录同级,不是
某个插件的私有数据),并分发 `onSnsDelete` / `onSnsCommentDelete`
回调(见 §2)。感知路线:hook WCDB 的 delete/execSQL(动态是真
DELETE、评论存储层硬删最终也落到这两处)+ update 里 SnsComment
的 commentflag bit 0 软删标记(WeKit 实证)。本层只感知与归档,
不拦截删除、不写微信的库。

归档读取:`getDeletedSnsList(limit)`(最新删除在前,行口径同
getSnsList,多 `deletedAt` 毫秒) `getDeletedSnsById(snsId)`
`getDeletedSnsComments(snsId)`(评论快照多 `contentText`)
`clearDeletedSns()`(清空归档)。归档开关:
`setSnsArchiveEnabled(bool)` / `isSnsArchiveEnabled()`(默认开;
只管存不存,删除回调照常分发)。上限:动态 500 条 / 评论 1000
条,超出丢最旧。**(第十二批起归档并入全量缓存:以上 API 改为
从缓存筛 `deleted` 条目,语义不变;开关与清空语义见下节。)**

媒体解析:`getSnsMediaList(snsId)` 从 TimeLineObject protobuf
解出媒体数组,每项含 id / type / title / description / url /
thumbUrl / width / height / hasLivePhoto(实况照片时另有
liveVideoUrl);`getSnsDetail(snsId)` 返回解析后的详情:
text(正文) / contentType(1=图片 2=纯文字 3=链接 5=视频
54=实况照片…) / userName / createTime / title / description /
media / mediaCount,并附 snsId 与 deleted(是否来自已删除
归档)。活行与已删除归档都可解。字段图出自 WeKit 的
TimelineObjectProto 生产模型;没有证据的字段(aeskey/md5 等)
不提供——url 是 CDN 地址,部分媒体是加密地址,能否直接下载
看地址本身,下不了就把 url 展示出来。内置演示插件:SnsGuard
(朋友圈守护)。

> 第十一批新增 **8** 个桥函数 + **2** 个回调。桥函数总数
> 由 332 增至 340。

### 朋友圈全量缓存(第十二批,WA 式「朋友圈增强」)

第十一批是「删的那一刻才截」;WA 的朋友圈增强是「缓存过的
朋友圈都有」——流经本地的帖子**全部**先缓存下来,删掉的在
缓存里照样在。第十二批把宿主 `WeChatSnsGuard` 演进成这个
形态(删除感知路线不变,在其上加持续缓存):

- **持续缓存**:与删除感知同层同源——hook 同一批 WCDB 候选
  类的 `insert`/`insertWithOnConflict`/`insertOrThrow`/
  `replace`/`replaceOrThrow`(写入后)与 `update`/
  `updateWithOnConflict`(写入后),只认 SnsMicroMsg.db 的
  `SnsInfo`/`SnsComment` 两张表,从 ContentValues 组装整行
  快照 upsert(update 的 values 常不带主键,键从 where/
  whereArgs 解 `snsId`/`commentSvrID`,解不出就跳过)。
  execSQL 形式的 INSERT 拿不到 ContentValues,不硬凑:只打
  一条日志(每表一次)。
- **存储统一**:新缓存文件 `files/WeBox/sns_cache.json` 存
  全部缓存帖与评论,每条带 `deleted` 标记 + `deletedAt` +
  `cachedAt`(BLOB 仍 Base64 原样存)。删除感知改为给缓存
  条目打标记;缓存里没有的条目以 deleted 状态直接插入(即
  第十一批的归档行为)。第十一批旧归档
  `sns_deleted_archive.json` 首次启动时并入缓存(标 deleted)
  并改名 `.migrated`,不再写它。
- **落盘策略**:内存态 + 脏标记 + 防抖落盘——变更后 2.5 秒
  无新变更才整文件写一次(单线程定时器);清空/开关变更立即
  落盘。进程被杀会丢最近几秒未落盘变更,可接受。
- **上限与淘汰**:帖子 2000 条 / 评论 3000 条,超限按龄淘汰,
  但 deleted 条目优先保留(先丢未删的最旧,再丢已删的最旧)。
- **总开关**:沿用 `setSnsArchiveEnabled(bool)` /
  `isSnsArchiveEnabled()`——关了既不缓存也不归档(删除不打
  标记),删除回调照常分发。

新 API:`getCachedSnsList(limit)`(全部缓存,createTime
新→旧,每条带 `deleted` 标记及解出的 `text`/`mediaCount`/
`contentType`)、`getCachedSnsById(snsId)`、`getCachedSnsCount()`
(只计动态)、`clearSnsCache()`(帖子+评论全清,含已删除)。
与第十一批的区别:`clearDeletedSns()` 现在**只清 deleted
条目**,未删缓存保留。`getDeletedSnsList/ById/Comments`
改为从缓存筛 deleted 条目(按 deletedAt 新→旧),语义不变。
`getSnsDetail`/`getSnsMediaList` 的字节来源优先序改为
**活行 → 缓存**(旧归档已并入缓存):第十二批起未删帖子在
活行查不到时也能走缓存兜底,`deleted` 字段表示该条是否
已被删除。内置插件 SnsGuard 改版:整页变「朋友圈缓存」
时间线(已删除条目带红色标记,顶部有总数/已删除数),面板
开关改名「朋友圈缓存」,多一个「清空缓存」。

> 第十二批新增 **4** 个桥函数。桥函数总数由 340 增至 344。

### API 冲千(第十三批,系统性铺满)

按用户口径系统性铺满:每个数据对象能读的字段都开接口、
每种查询维度都给齐、UI 视图工具成套、实用工具库扩容。
设备域按用户修正只留用户直用项(品牌/型号/系统版本/
屏幕/电池/内存存储/网络类型/微信版本与安装时间),砍掉
fingerprint/board/CPU abi/传感器/底层系统设置;工具域
砍冷门编码算法,只留日常实用的字符串/日期/JSON/文件/
数字格式化。每个 API 都是真实现(字段 getter 走既有
Bean/存储层路线,统计走只读 SQL,UI 走真实 View 操作),
无同义改名、无空壳。签名以源码为准(个别函数带 activity
参数:窗口类 UI 函数传 `getTopActivity()`)。

**消息字段直读(按 msgId / msgSvrId)(69 个,`WeChatMsgFields`)**:

`getMsgType` `getMsgTalker` `getMsgSender` `getMsgContent` `getMsgRawContent` `getMsgCreateTime` `getMsgIsSend` `getMsgSvrId` `getMsgSourceById` `getMsgAtUsers` `getMsgIdBySvrId` `getMsgTypeBySvrId` `getMsgTalkerBySvrId` `getMsgSenderBySvrId` `getMsgContentBySvrId` `getMsgCreateTimeBySvrId` `getMsgIsSendBySvrId` `isMsgText` `isMsgImage` `isMsgVoice` `isMsgVideo` `isMsgEmoji` `isMsgApp` `isMsgSystem` `isMsgQuote` `isMsgPat` `isMsgFile` `isMsgRecalled` `isMsgAtMe` `isMsgGroupChat` `isMsgLink` `isMsgTransfer` `isMsgRedPacket` `isMsgLocation` `isMsgShareCard` `getMsgImageMd5` `getMsgImageBigUrl` `getMsgImageMidUrl` `getMsgImageThumbUrl` `getMsgImageKey` `getMsgFileTitle` `getMsgFileSize` `getMsgFileExt` `getMsgFileMd5` `getMsgFileUrl` `getMsgFileKey` `getMsgQuoteTitle` `getMsgQuoteContent` `getMsgQuoteSender` `getMsgQuoteDisplayName` `getMsgQuoteType` `getMsgPatFromUser` `getMsgPatTargetUser` `getMsgPatTemplate` `getMsgPatTime` `getMsgAppTitle` `getMsgAppDesc` `getMsgAppUrl` `getMsgAppType` `getMsgAppSourceName` `getMsgLocationX` `getMsgLocationY` `getMsgLocationLabel` `getMsgLocationPoiName` `getMsgLocationScale` `getMsgVoiceLengthMs` `getMessageMap` `getMessageMapBySvrId` `getMsgField`

**消息查询组合与聊天统计(102 个,`WeChatMsgStats`)**:

`countTextMessages` `countImageMessages` `countVoiceMessages` `countVideoMessages` `countEmojiMessages` `countAppMessages` `countLocationMessages` `countShareCardMessages` `countVoipMessages` `countSystemMessages` `countTransferMessages` `countRedPacketMessages` `countAllTextMessages` `countAllImageMessages` `countAllVoiceMessages` `countAllVideoMessages` `countAllEmojiMessages` `countAllAppMessages` `countAllSystemMessages` `countAllMessagesByType` `countGroupMessages` `countPrivateMessages` `countOfficialMessages` `countSentMessages` `countReceivedMessages` `getTextMessages` `getEmojiMessages` `getAppMessages` `getLocationMessages` `getShareCardMessages` `getVoipMessages` `getAllTextMessages` `getAllImageMessages` `getAllVideoMessages` `getAllVoiceMessages` `getAllAppMessages` `getAllEmojiMessages` `getAllSystemMessages` `getAllMessagesByType` `getMessagesByTypes` `countMessagesByTypes` `countMessagesBySender` `getMessagesBySender` `countMyMessages` `countTheirMessages` `getMyMessages` `getTheirMessages` `countMessagesYesterday` `countMessagesYesterdayIn` `countMessagesThisWeek` `countMessagesThisWeekIn` `countMessagesThisMonth` `countMessagesThisMonthIn` `countMessagesLastDays` `countMessagesLastDaysIn` `countMessagesSince` `countMessagesSinceIn` `countMessagesBetweenAll` `getMessagesTodayList` `getAllMessagesToday` `getMessagesYesterdayList` `getAllMessagesYesterday` `getMessagesThisWeekList` `getMessagesThisMonthList` `getAllMessagesSince` `getAllMessagesBetween` `getMessagesBefore` `getMessagesSinceIn` `getMessagesOnDate` `countMessagesOnDate` `countKeywordMessages` `countKeywordMessagesIn` `searchMessagesSince` `searchMessagesBetween` `searchMessagesInTalkerBetween` `getKeywordTopTalkers` `searchMessagesByRegex` `getMessagesAround` `getFirstMessage` `getFirstMessageTime` `getLastMessageTime` `getEarliestMessage` `getLatestMessageAll` `getRandomMessage` `getLongestMessage` `getMessageCountByDay` `getMessageCountByMonth` `getMessageCountByHour` `countMessagesByHour` `getMessagesByHour` `getBusiestHour` `getTopTalkers` `getTopGroupTalkers` `getTopPrivateTalkers` `getMostActiveTalker` `getGroupTopSpeakers` `getGroupMemberMessageCount` `getGroupActiveMemberCount` `getGroupSilentMembers` `getChatSpanDays` `getAvgMessagesPerDay` `exportMessagesText`

**联系人 / 标签 / 群深化(54 个,`WeChatContactExt`)**:

`getContactPyInitial` `getContactQuanPin` `getContactVerifyFlag` `getContactLabelIds` `getContactLabelIdList` `getContactEncryptWxid` `getContactAvatarBig` `getContactField` `isVerifiedAccount` `getFriendsWithRemark` `getFriendsWithoutRemark` `countFriendsWithRemark` `countFriendsWithoutRemark` `getFriendsByPyInitial` `getContactsByPyInitial` `countLabeledFriends` `getVerifiedAccountList` `getVerifiedAccountCount` `getOpenImContactList` `getOpenImContactCount` `getDeletedContactList` `getDeletedContactCount` `countBlacklisted` `getImChatroomList` `getImChatroomCount` `getLabelIdByName` `getLabelNameById` `getAllLabelIds` `getLabelCount` `getMostUsedLabel` `getFriendRequestList` `getFriendRequestMessages` `getGroupNotice` `getGroupNoticeEditor` `getGroupNoticeTime` `getGroupName` `getGroupOwnerName` `getGroupAvatarUrl` `getGroupsOwnedBy` `getMyOwnedGroups` `countGroupsOwnedBy` `getBiggestGroup` `getGroupTotalMembers` `getAverageGroupSize` `isGroupMember` `getGroupMemberIndex` `getGroupMemberNickname` `getGroupMemberRemark` `getGroupMemberAvatarUrl` `getGroupMemberInfo` `getGroupMembersInfo` `getCommonGroupNames` `getCommonGroupCount` `getFriendsByMessageCount`

**朋友圈深化(互动 / 字段 / 缓存侧)(59 个,`WeChatSnsExt`)**:

`getSnsLikes` `getSnsCommentRows` `getSnsLikeCount` `getSnsRealCommentCount` `getSnsLikeUsers` `getSnsCommentUsers` `getSnsInteractionUsers` `getSnsCommentsByUser` `getSnsLastInteractionTime` `isSnsLikedByMe` `getMyLikedSnsIds` `getMyLikedSnsCount` `getSnsLikesReceivedCount` `getSnsCommentsReceivedCount` `getSnsInteractionsReceivedCount` `getWhoLikedMe` `getLikesGivenTo` `getSnsUserName` `getSnsCreateTimeSec` `getSnsTypeValue` `getSnsSourceType` `getSnsText` `getSnsContentType` `getSnsTitle` `getSnsDescription` `getSnsMediaCount` `getSnsMediaUrls` `getSnsThumbUrls` `getSnsFirstMediaUrl` `getSnsVideoUrl` `getSnsByContentType` `getSnsImagePosts` `getSnsVideoPosts` `getSnsTextPosts` `getSnsLinkPosts` `searchSnsByKeyword` `getSnsTotalMediaCount` `getSnsTodayCount` `getSnsTodayList` `getSnsBetween` `getSnsBySourceType` `countSnsBySourceType` `getMySnsList` `getMySnsCount` `getSnsUserStats` `getSnsFirstTimeByUser` `getSnsLastTimeByUser` `getCachedSnsDeletedCount` `getCachedSnsByUser` `getCachedDeletedSnsByUser` `getCachedSnsCountByUser` `getCachedSnsAuthors` `searchCachedSns` `getCachedSnsMediaTotal` `isSnsCached` `isSnsMarkedDeleted` `getCachedSnsText` `getCachedSnsMediaList` `getDeletedSnsCommentCount`

**会话字段直读与分类计数(16 个,`WeChatConversationExt`)**:

`getConversationDigest` `getConversationDigestUser` `getConversationContent` `getConversationMsgType` `getConversationFlag` `getConversationParentRef` `getConversationMsgCount` `getConversationIsSend` `getConversationField` `getTotalConversationMsgCount` `countGroupConversations` `countPrivateConversations` `countOfficialConversations` `countTopConversations` `countDndConversations` `countAtMeConversations`

**UI 视图工具(给美化回调与整页插件)(169 个,`WeChatUiTools`)**:

`dp2px` `px2dp` `sp2px` `px2sp` `dp2pxGlobal` `px2dpGlobal` `findViewByIdIn` `findViewByClass` `findViewsByClass` `findViewByText` `findViewByExactText` `findParentByClass` `getViewClassName` `getViewSimpleClassName` `getViewId` `getViewIdName` `setViewIdValue` `getViewVisibility` `getViewVisibilityName` `setViewVisibility` `setViewVisibilityByName` `showView` `hideView` `goneView` `isViewVisible` `isViewShown` `isViewGone` `getViewWidth` `getViewHeight` `getViewMeasuredWidth` `getViewMeasuredHeight` `measureViewWidth` `measureViewHeight` `getViewLeft` `getViewTop` `getViewScreenX` `getViewScreenY` `getViewCenterScreenX` `getViewCenterScreenY` `isViewOnScreen` `getViewAlphaValue` `setViewAlphaValue` `setViewEnabledState` `isViewEnabledState` `setViewClickableState` `setViewSelectedState` `isViewSelectedState` `setViewFocusableState` `requestViewFocus` `clearViewFocus` `isViewFocused` `performViewClick` `performViewLongClick` `bringViewToFront` `getViewTagValue` `setViewTagValue` `getViewContentDescription` `setViewContentDescription` `setViewElevationPx` `getViewRotationValue` `setViewRotationValue` `setViewScale` `setViewTranslation` `invalidateView` `getViewLayoutWidth` `getViewLayoutHeight` `setViewLayoutSize` `setViewLayoutSizeDp` `getViewMargins` `setViewMargins` `setViewMarginsDp` `setViewPaddingPx` `setViewPaddingDp` `getViewPadding` `getViewWeight` `setViewWeight` `setViewMinSize` `getChildCountOf` `getChildViewAt` `getParentView` `addChildView` `removeChildView` `removeViewFromParent` `removeAllChildViews` `getChildIndex` `countViewsInTree` `getViewText` `setViewText` `appendViewText` `getViewTextLength` `getViewHintText` `setViewHintText` `getTextSizePx` `setTextSizeSp` `setTextSizePx` `setTextColorValue` `setTextColorHex` `getTextColorValue` `setTextBold` `setTextItalic` `setTextStyleValue` `setTextGravityValue` `getTextGravityValue` `setTextMaxLines` `getTextMaxLines` `setTextMinLines` `setTextSingleLine` `setTextAllCaps` `getTextLineCount` `setTextLetterSpacing` `getTextLetterSpacing` `setTextLineSpacing` `setTextUnderline` `setTextStrikeThrough` `setEditSelection` `getEditSelectionStart` `getEditSelectionEnd` `selectAllEditText` `setEditInputType` `getEditInputType` `setImageFromFile` `setImageScaleType` `getImageScaleType` `setImageTintColor` `clearImageTint` `getImageIntrinsicSize` `setViewBackgroundColorValue` `setViewBackgroundHex` `setViewCornerBackground` `setViewStrokeBackground` `setViewGradientBackground` `setViewCircleBackground` `clearViewBackground` `animateViewAlpha` `animateViewTranslation` `animateViewScale` `animateViewRotation` `cancelViewAnimation` `getViewScrollX` `getViewScrollY` `scrollViewTo` `smoothScrollViewTo` `scrollViewToTop` `scrollViewToBottom` `isViewChecked` `setViewChecked` `getViewProgress` `setViewProgress` `getViewMaxProgress` `viewToImageFile` `activityToImageFile` `getStatusBarHeightPx` `getNavigationBarHeightPx` `getScreenWidthDp` `getScreenHeightDp` `getScreenOrientationName` `getWindowBrightnessValue` `setWindowBrightnessValue` `setKeepScreenOn` `setStatusBarColorValue` `setNavigationBarColorValue` `setActivityTitleText` `finishActivity` `isKeyboardVisible` `getFocusedView` `getFocusedViewText` `getFocusedViewClassName` `getRealScreenSize` `getScreenRefreshRate`

**设备 / 系统读数(只留用户直用项)(56 个,`WeChatDeviceInfo`)**:

`getBuildBrand` `getBuildManufacturer` `getBuildProduct` `getBuildDevice` `getBuildDisplay` `getBuildId` `getBuildTime` `getAndroidRelease` `getAndroidSdkInt` `getAndroidCodename` `getAndroidSecurityPatch` `getDeviceName` `getScreenInches` `getScreenResolutionText` `getScreenAspectRatio` `getBatteryStatusText` `getBatteryHealthText` `getBatteryPluggedText` `isBatteryPresent` `getBatteryTechnology` `isWifiConnected` `isMobileConnected` `isVpnActive` `isEthernetConnected` `hasInternet` `isNetworkMetered` `isNetworkRoaming` `getActiveNetworkTypeName` `getDownstreamBandwidthKbps` `getUpstreamBandwidthKbps` `getWeChatInstallTime` `getWeChatUpdateTime` `getAppInstallTime` `getAppUpdateTime` `getAppVersionNameOf` `getAppVersionCodeOf` `getAppLabelOf` `isSystemApp` `getInstalledAppCount` `getHostPackageName` `getHostTargetSdk` `getHostAppName` `getHostDataDirPath` `getHostFilesDirPath` `getHostCacheDirPath` `getHostExternalFilesPath` `getSdcardPath` `isSdcardMounted` `getDiskFreeForPath` `getDiskTotalForPath` `getSystemCountry` `getSystemLocaleTag` `is24HourFormat` `getBootTimeMillis` `getCurrentTimeSeconds` `getTimeZoneOffsetHours`

**实用工具库(字符串 / 数字 / 日期 / 集合 / JSON / 文件 / 颜色 / 摘要)(258 个,`WeChatToolExt2`)**:

`strLength` `strIsEmpty` `strIsBlank` `strTrim` `strUpper` `strLower` `strCapitalize` `strReverse` `strRepeat` `strReplace` `strReplaceRegex` `strContains` `strContainsIgnoreCase` `strStartsWith` `strEndsWith` `strIndexOf` `strLastIndexOf` `strSubstring` `strSubstringAfter` `strSubstringBefore` `strSubstringAfterLast` `strSubstringBeforeLast` `strSplit` `strSplitLines` `strJoin` `strPadStart` `strPadEnd` `strCountMatches` `strRemovePrefix` `strRemoveSuffix` `strMatchesRegex` `strFindFirst` `strFindAll` `strFindAllGroups` `strTruncate` `strMiddleEllipsis` `strWordCount` `strLineCount` `strByteLength` `strCharAt` `strFirstChars` `strLastChars` `strKeepDigits` `strKeepLetters` `strRemoveAllRegex` `strIsNumeric` `strIsDigits` `strIsLetters` `strContainsChinese` `strCountChinese` `strIsEmail` `strIsPhoneCn` `strIsUrl` `strMaskMiddle` `strCamelToSnake` `strSnakeToCamel` `strStripHtml` `strEscapeHtml` `strUnescapeHtml` `strToIntList` `strDomainOfUrl` `strFileNameOfUrl` `strLevenshtein` `strSimilarity` `strFormat` `numClampInt` `numClampLong` `numClampDouble` `numAbsInt` `numAbsLong` `numAbsDouble` `numMaxInt` `numMinInt` `numPow` `numSqrt` `numRound` `numFloor` `numCeil` `numPercent` `numPercentText` `numFormatDecimal` `numFormatThousands` `numFormatMoney` `numFormatCountCn` `numFormatBytes` `numFormatDuration` `numFormatDistance` `numToHex` `numFromHex` `numToBinary` `numToOctal` `numRandomInt` `numRandomLong` `numRandomDouble` `numIsPrime` `numGcd` `numLcm` `numFactorial` `numDigitSum` `numIsEven` `numIsOdd` `numParseInt` `numParseLong` `numParseDouble` `numSumList` `numAvgList` `numMaxInList` `numMinInList` `numMedianInList` `dateNowSeconds` `dateParse` `dateAddDays` `dateAddHours` `dateAddMinutes` `dateAddSeconds` `dateAddWeeks` `dateAddMonths` `dateAddYears` `dateDiffDays` `dateDiffHours` `dateDiffMinutes` `dateDiffSeconds` `dateDiffYears` `dateStartOfDay` `dateEndOfDay` `dateStartOfMonth` `dateEndOfMonth` `dateStartOfWeek` `dateEndOfWeek` `dateStartOfYear` `dateYearOf` `dateMonthOf` `dateDayOf` `dateHourOf` `dateMinuteOf` `dateSecondOf` `dateWeekdayOf` `dateWeekdayTextCn` `dateDayOfYearOf` `dateWeekOfYearOf` `dateQuarterOf` `dateIsLeapYear` `dateDaysInMonth` `dateIsToday` `dateIsYesterday` `dateIsTomorrow` `dateIsThisWeek` `dateIsThisMonth` `dateIsWeekend` `dateIsSameDay` `dateFromYmd` `dateFromYmdHms` `dateAgeYears` `dateTimeAgoText` `dateFormatCn` `dateTodayText` `listSizeOf` `listIsEmptyOf` `listGetAt` `listGetStringAt` `listFirstOf` `listLastOf` `listContainsValue` `listIndexOfValue` `listReversedOf` `listSortedStrings` `listSortedNumbers` `listDistinctValues` `listTakeOf` `listDropOf` `listChunkedOf` `listFilterContains` `listRandomItem` `listShuffledOf` `listCountValue` `listColumnOf` `listSortMapsByKey` `listFilterMaps` `mapGetString` `mapGetInt` `mapGetLong` `mapGetDouble` `mapGetBoolean` `mapHasKey` `mapKeysOf` `mapSizeOf` `jsonGetStr` `jsonGetIntValue` `jsonGetLongValue` `jsonGetDoubleValue` `jsonGetBoolValue` `jsonGetObjText` `jsonGetArrText` `jsonArrLength` `jsonArrItemText` `jsonArrToStrList` `jsonKeysOf` `jsonHasKey` `jsonIsValid` `jsonPretty` `jsonGetPath` `jsonRemoveKey` `jsonPutValue` `jsonMerge` `jsonFlatten` `fileLineCount` `fileReadLines` `fileReadFirstLines` `fileReadLastLines` `fileTreeSize` `fileCountInTree` `fileListByExt` `fileListSortedByTime` `fileNewestInDir` `fileOldestInDir` `fileFindByName` `fileMimeType` `fileIsEmptyFile` `fileParentPath` `fileNameNoExt` `fileToBase64` `fileWriteBase64` `fileAppendLine` `fileCopyDir` `fileHumanSize` `fileTouch` `fileSetModified` `zipEntryList` `zipEntryCount` `colorParse` `colorToHex` `colorRedOf` `colorGreenOf` `colorBlueOf` `colorAlphaOf` `colorArgbOf` `colorRgbOf` `colorBlend` `colorDarken` `colorLighten` `colorWithAlpha` `colorIsDark` `textSha512` `fileSha512` `textHmacSha256` `textCrc32` `fileCrc32` `textHexEncode` `textHexDecode` `textGzipBase64` `textUngzipBase64` `textAesEncrypt` `textAesDecrypt` `imageWidthOf` `imageHeightOf` `imageMimeOf` `imageScaleToFile` `imageRotateToFile`

**自身账号 / 会话类型 / SQL 便捷口径(28 个,`WeChatHostExt`)**:

`getSelfNickname` `getSelfGender` `getSelfGenderText` `getSelfSignature` `getSelfCity` `getSelfProvince` `getSelfCountryCode` `getSelfAvatarUrl` `getSelfAvatarSmallUrl` `getSelfDisplayName` `getSelfConfigValue` `isGroupTalker` `isImChatroomTalker` `isOpenImTalker` `isFileHelperTalker` `isSystemTalker` `isPrivateTalker` `getTalkerType` `getCurrentChatType` `querySqlCount` `querySqlFirstValue` `querySqlColumn` `querySnsSqlCount` `querySnsSqlFirstValue` `querySnsSqlColumn` `isMainThread` `getCurrentThreadName` `getActiveThreadCount`

**插件生态 / 宿主(32 个,桥内直写)**:

`getApiCount` `getApiNames` `getApiVersion` `getPluginCount` `getPluginIdList` `getPluginNameById` `getPluginVersionById` `getPluginAuthorById` `getPluginUpdateTimeById` `isPluginInstalled` `isPluginEnabledById` `pluginHasSettingsPanel` `pluginHasPage` `getCurrentPluginName` `getCurrentPluginVersion` `getCurrentPluginAuthor` `getSharedKeysWithPrefix` `hasSharedKey` `getSharedCount` `setSharedMap` `getForegroundActivityClass` `getForegroundActivitySimpleName` `getForegroundPackageName` `notifyWithId` `cancelNotificationById` `cancelAllNotifications` `hasClipboardText` `clearClipboardText` `vibratePattern` `cancelVibrate` `hasVibrator` `showLongToast`

> 第十三批新增 **843** 个桥函数。桥函数公开名总数
> 由 322 增至 1165(`grep -c ' fun ' ApiBridge.kt` = 1206,
> 含 private 内部函数与重载;`getApiCount()` 反射实测
> declaredMethods = 1213)。PRELUDE 包装与桥函数名差集为 0。
### 未落地(第九批评估后跳过,不硬凑)

- `setFriendRemark(wxid, remark)`:备注必须走微信存储层(联系人
  存储对象)更新才不被覆盖/不同步;宿主未定位联系人存储对象,
  参考实现(WeKit/WeChatKit)亦无此路线。禁止直写 rcontact 表,
  故跳过。
- `getFavoritesList(limit)`:收藏在参考代码里走 WCDB ORM builder
  查询、无原始 SQL 证据,表名/所在库均无实证(WeKit 只能在收藏
  列表 UI 适配器层拦截),不编造表名,故跳过。
- `onBindSnsItem(view, snsInfo)`(第九批 G):朋友圈时间线适配器
  的条目绑定方法在 WeKit/WeChatKit 里均无定位证据(WeKit 的朋友圈
  条目处理都从其他 hook 拿到的 View 里反解 SnsInfo,从不挂适配器
  绑定点),不硬凑,故跳过。

### Hook / 反射 / 类加载(高级)

`hookBefore` `hookAfter` `hookReplace` `unhook`
`findClassList` `findMemberList` `firstMethod` `firstField`
`firstConstructor` `getField` `setField` `invokeMethod` `createInstance`
`loadDex` `loadJar` `loadJava` `sendNetScene`
`compileSnapshot/evalSnapshot` 为永久桩(无兼容路线)

### 脚本预置(PRELUDE)

`log(msg)` 写 LSPosed 日志(前缀 [WeBox])
`getTopActivity()` 当前前台 Activity(已处理平板双栏锚点)
`setClick(view, "方法名")` —— **给 View 绑点击的唯一正确姿势**,见第 6 节
函数式适配:`consumer{}` / `function{}` 等(ScriptFn)

### 界面美化回调(第九批 G)

给插件在微信原生界面上做轻量装饰的回调,与 `onBindChatItem`
同模型:宿主在对应绑定点分发,**主线程、高频、只许轻量 view
操作**(别查库、别发网络、别弹窗);没有插件声明时宿主零开销。

- `onBindConversationItem(view, conversationBean)`:微信主页会话
  列表每行绑定完成时触发。`view` 是行根 View(会被复用,装饰前
  先清理自己上次加的东西,参考 ChatTimeTag 的 tag 缓存法);
  `conversationBean` 是 ConversationBean(username/unReadCount/
  content/conversationTime 等)。
- `onProfilePage(view)`:切到「我」页、页面根视图创建完成时
  触发,`view` 是整页根 View。
- 配套工具:`isNightMode()` 判断当前深浅色,装饰配色跟随其
  返回值,别写死颜色。
- `onBindSnsItem` 未落地(朋友圈适配器绑定点无定位证据),见
  上文「未落地」。

### 插件整页界面(第九批 H)

插件可以给自己做一整页设置/功能界面("在模块里装软件"),
二选一定义:

```java
// 形式一(优先):自建整页 View 返回
android.view.View onCreatePage() {
    // 用 getTopActivity() 当 Context 建 UI,返回根 View
}

// 形式二:往宿主给的容器里加视图
void buildPage(android.view.ViewGroup container) {
    container.addView(...);
}
```

宿主行为(**双模式**,插件按体量自选):管理页点「设置」时——
只写了 `openSettings()` 的开**小面板**(小插件);只写了页面
方法的直接开**整页**(大插件);两者都写时先开小面板,面板里
调 `openMyPage()` 跳整页(跳转前先关掉自己的面板弹窗,不然
弹窗窗口会盖在整页上面)。整页是真页面:宿主把页面根视图挂到
当前 Activity 内容根上全屏覆盖,顶部标题栏(← 返回 + 插件名),
右侧滑入动画,系统返回键可退,关页自动回到插件管理。任一路
构建失败/返回空自动落到另一路,两路都失败才提示。页面里调
参、存 config 全归插件(照常用 `getString/putString` 等),
宿主不干涉内容。红线同面板:点击用 `setClick(view, "方法名")`,
禁止 `(Listener) this`;颜色用 `Color.argb()`;配色可先问
`isNightMode()`。内置演示:ChatTimeTag 的设置页已抽成
`buildSettingsView(ctx)`,`openSettings()` 与 `onCreatePage()`
共用同一套控件,小面板底部有「整页界面 →」按钮演示跳转。

## 5. 数据 Bean

`MsgInfoBean`(消息:talker、content、type、msgId、createTime 毫秒…)
`FriendInfoBean` / `GroupInfoBean` / `GroupMemberBean`(联系人与群)
`ConversationBean`(会话)`ContactLabelBean`(标签)
`PayMsgBean`(支付)`RedPacketBean`(红包)

> `revokeMsg(msgId)` 构造器形态说明(8.0.80 真机实证):微信 8.0.80 的
> NetSceneRevokeMsg 构造器是 `(d1, String, MsgInfo)` 形,不是 WeKit
> 旧版的 `(MsgInfo, String, String)` 形;宿主按构造器形态自适应,
> d1 首参用消息的 svrId/talker 反射拼,拼不出只打日志(含 d1 的全部
> 构造器与字段)不硬调。真机仍待验证。

## 6. 红线与坑(全是真机踩出来的)

1. **禁止 `(SomeListener) this` 这种把脚本对象强转成监听器的写法**:
   Android 上走 Proxy 分发,解释器为空,回调里一赋值就 NPE 闪退。
   点击一律 `setClick(view, "onXxxClick")`,宿主侧转发。
2. **方法不存在的调用会抛 EvalError,它穿透脚本的 try/catch**
   (脚本 catch 只接得住被调用方法抛出的异常)。调系统 API 前先确认
   方法真实存在——例:`Window` 没有 `setBlurBehindRadius`,
   模糊半径只能写 `LayoutParams.blurBehindRadius` 再 `setAttributes`。
3. 语句**分号别省**:省略分号的 WA 老插件需要手动补。
4. 颜色字面量别写超过 `0x7FFFFFFF` 的 hex(解析溢出),用 `Color.argb()`。
5. 发送类 API 异步:返回 true 只是已提交。
6. `onBindChatItem` 在主线程且高频:只做轻量 UI 操作,别查库别发网络。
   聊天头像是 MaskLayout 包着的,**永远别移动/包裹头像 View 本身**,
   要挂东西包整个 MaskLayout 单元,且外层高度用 WRAP_CONTENT。
7. 超大插件(2000+ 行)加载要几秒,属 BeanShell 本身慢,无解。
8. 插件改完要重新导入(卸载旧的再导入),或用管理页的卸载+导入。

## 7. 最小示例

```java
void onLoad() {
    log("hello from my plugin");
}

void onHandleMsg(Object msg) {
    if (msg.isText() && "在吗".equals(msg.getContent())) {
        sendText(msg.getTalker(), "在");
    }
}

void openSettings() {
    // 自己建 Dialog 面板;配置用 putString/getString 存
}
```
