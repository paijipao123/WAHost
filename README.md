# WeBox

**纯插件宿主**：一个本体零功能的 LSPosed 微信模块。模块本体只提供宿主能力——消息事件分发、插件加载/启停管理、生态兼容 API 层、插件管理页；**想要什么功能，就装什么插件**（既有生态格式的 BeanShell 脚本插件）。

兼容微信 **8.0.76–8.0.80**（主测 **8.0.80**），包名 `simple.hook.webox`。定位全部走「特征串 + 结构特征」多候选匹配、不写死混淆名；但**未经真机验证**，首次运行务必按下方「兼容性与验证」看日志确认命中。

仓库附带一个官方示例插件 [`plugins/AntiRecall`](plugins/AntiRecall/)（消息防撤回），演示插件 API 的完整用法——防撤回本身也是插件，本体里没有这个功能。

## 本体（宿主）提供什么

| 能力 | 说明 |
|---|---|
| LSPosed 入口 | Tinker 补丁应用后（Application.onCreate）以真实 classLoader 初始化，仅微信主进程 |
| DexKit 定位服务 | 按「等值特征串 + 结构特征（包范围/参数签名/返回类型/数字常量）」多候选定位微信内部类/方法（不硬编码混淆名），结果按宿主 versionName+versionCode 缓存、微信升级自动失效重扫；定位串与结构条件取自 Ujhhgtg/WeKit 最新代码并逐项注明出处（见 `core/Targets.kt`） |
| 消息事件分发 | hook MsgInfoStorage 入库方法（主 `protect:c2c…` + 备 `processAddMsg…` 两条候选都挂、按 msgId 去重；全灭时用 WCDB message 表 insert 兜底），分发 `onHandleMsg`；ChatFooter 发送监听分发 `onClickSendBtn`；chatroom 表更新推导 `onMemberChange`；fmessage 表插入推导 `onNewFriend` |
| 插件运行时 | 每插件一个 BeanShell 解释器（原版 bsh 2.0b6），独立命名空间与配置 |
| 插件管理 | 微信设置页菜单「WeBox 插件管理」（同进程，启停立即生效，可触发插件 `openSettings`）+ 模块 App 设置页（启停下次启动生效） |
| 生态兼容 API 层 | 见下方清单 |

## 插件怎么装

主目录在**微信自己的私有目录**里（沿用既有生态的放法，不受存储重定向/隔离影响）：

```
/data/data/com.tencent.mm/files/WeBox/plugins/
└── <插件目录>/
    ├── info.prop     # name/author/version/updateTime(YYYYMMDD)
    ├── main.java     # BeanShell 脚本
    └── config.prop   # 运行时自动生成(插件配置)
```

备用目录 `/storage/emulated/0/WeBox/plugins/`（同样的结构）也会被扫描，两处合并加载，**同名插件以私有目录为准**。注意：装了存储重定向的设备上微信进程读不到备用目录（日志里该目录 `子目录=0`），请优先用主目录；主目录需用 root 文件管理器（或 adb）把插件文件夹放进去，或者直接在微信内「设置页菜单 → WeBox 插件管理 → 导入插件」选插件 zip 导入（自动解压进私有目录并立即加载，zip 里含一层插件文件夹、或根目录直接是 `info.prop + main.java` 都行）。放好后重启微信即加载；目录里放 `disabled.flag` 文件即禁用（管理页开关就是干这个的）。扫描时每个目录的路径、`exists`、子目录数都会打进日志（`[WeBox] PluginScanner: 目录 …`），扫不到插件先看这行定位。

## 兼容性与验证（8.0.76–8.0.80，主测 8.0.80）

**未经真机验证。** 本机无 Android 环境，定位串与结构条件取自 WeKit 最新代码；而 WeKit 自己的 dex-test 兼容门只覆盖微信 **8.0.65–8.0.78**（其 AGENTS.md），8.0.79/8.0.80 超出上游验证范围，本项目的 8.0.80 定位属按其最新实现外推。能否命中以真机日志为准：

1. 装好模块、启用并重启微信后，打开 LSPosed 日志，搜 `[WeBox] Targets:`；
2. 逐行确认每个目标的值不是 `null`、没有「定位失败」：MsgInfo 类 / MsgInfoStorage 类 / 消息入库方法(主) / 消息入库方法(备) / NetSceneSendMsg 类+构造器 / NetSceneQueue 类+post / ChatFooter 发送方法 / MMKernel 三件套；
3. 插件侧看 `[WeBox] PluginHost:` 的加载日志，防撤回插件应打「XmlParser 候选 N 个,精选: …」与「防撤回已生效」；打「未定位到 XmlParser」即该插件在当前版本未生效（不影响其他插件）；
4. 定位缓存按微信 versionName+versionCode 隔离，微信升级后会自动重新全量定位，不用手动清缓存。

**8.0.80 上风险最高的定位点**（按失效影响排序，均为推断、未验证）：

| 定位点 | 依据 | 失效后果 |
|---|---|---|
| NetSceneSendMsg 构造器 | `[mergeMsgSource]…` 日志串 + `(String,String,int,int,Object[,String])` 两组参数（WeKit `WeMessageApi.ctorNetSceneSendMsg`） | `sendText` 整体失效（类定位与构造器同源，一起失配） |
| ChatFooter 发送方法 | `MicroMsg.ChatFooter` + `send msg onClick`，限定 `com.tencent.mm.pluginsdk.ui.chat` 包（WeKit `WeChatInputBarMenuApi.methodSendMessage`）；输入条是新版 Mvvm 化重构的高发区 | `onClickSendBtn` 回调失效（消息收发分发不受影响） |
| 消息入库方法(备) | MsgInfoStorage 声明类 + `MsgInfo processAddMsg insert db error`（WeKit `WeMessageApi.methodMsgInfoStorageInsertMessage`），本轮新增候选，8.0.80 上完全未验证 | 仅少一条兜底分发路径；主方法 `protect:c2c msg should not here` 命中即可 |
| XmlParser 解析方法（防撤回插件） | `MicroMsg.SDK.XmlParser` + `[ %s ]`，再按 platformtools 包 + 返回 Map + `(String,String)` 签名精选（WeKit `WeXmlParserApi`） | 防撤回插件不生效；SDK 层相对稳定，风险低于上三项 |
| MMKernel 链 | `MicroMsg.MMKernel` / `MMKernel.CoreStorage` / `MicroMsg.ConfigStorage` 三组等值串（WeKit `WeDatabaseApi`） | 仅 `getLoginWxid` 取不到值（本就是尽力而为） |
| 主库句柄链 | MMKernel `getStorage`（`mCoreStorage not initialized!`，WeKit `WeDatabaseApi.methodGetStorage`）+ SqliteDB wrapper 类（`MicroMsg.SqliteDB` / `sql is null `，WeKit `WeDatabaseApi.classSqliteDbWrapper`） | 联系人/群查询退回截获连接兜底（v9 实证该兜底不可靠：查询全灭且疑似抢连接池引发 ANR）；日志搜 `DbCapture: 存储层 DB 句柄就绪` 确认主通道 |
| ImportMultiVideo 类 | 主：`MicroMsg.GetVideoMetadata` + `get video file name, dataString ` 等值串（WeKit `WeMessageApi.classImportMultiVideo`）；备：单串包含匹配；再备：7 参构造器 `(Context, List, ?, String, int, ?, Boolean)` 结构定位 + Thread 子类校验 | `sendVideo` 不可用（日志会明确写「ImportMultiVideo 未定位，sendVideo 不可用」） |
| NetSceneRevokeMsg 构造器 | 类 `MicroMsg.NetSceneRevokeMsg`（modelsimple 包）命中后纯结构挑 `(MsgInfo, String, String)` 构造器，使用时另有反射枚举兜底 | `revokeMsg` 返回 false 并打明确日志 |
| 表情发送组件 | `MicroMsg.emoji.EmojiMgrImpl` / `MicroMsg.emoji.EmojiInfoStorage` / `MicroMsg.emoji.EmojiStorageMgr` 等值串组 + EmojiInfo 未混淆类名（WeKit `WeServiceApi`/`WeMessageApi.sendEmoji`） | `sendEmoji` 返回 false 并打明确日志 |
| 拍一拍组件（第三批） | PatMsgExtension 类 `MicroMsg.PatMsgExtension` / `insert pat msg %d %s %s` + NetSceneSendPat 类串与 `(Pair, String, String, int)` 构造器（WeKit `WeMessageApi.sendPat`）；服务上的模板串/Pair 生成方法使用时按签名反射挑 | `sendPat` 返回 false 并打明确日志 |
| 媒体发送方法（第三批） | 纯参数签名 `(WXMediaMessage, String, String, String, int, String)` 全局搜方法（WeKit `WeMessageApi.methodShareFile`，无特征串可用） | `sendMediaMsg`/`share*` 返回 false 并打明确日志 |
| NetSceneVerifyUser 构造器（第三批） | 类 `MicroMsg.NetSceneVerifyUser.dkverify` / `getLabelIdList, %s`（pluginsdk.model 包）+ `(int, String, String, int, String, int, ?, ?)` 结构过滤（WeKit `WeContactApi`） | `verifyUser` 打日志后无操作 |
| 群成员管理构造器（第三批） | 三个 NetScene 类串 `MicroMsg.NetSceneAddChatRoomMember` / `/cgi-bin/micromsg-bin/delchatroommember` / `MicroMsg.NetSceneInviteChatRoomMember` + 各自构造器签名（WeKit `WeGroupApi`） | 对应群操作打日志后无操作 |
| 改标签组件（第三批） | NetSceneModifyContactLabelList 类串 `/cgi-bin/micromsg-bin/modifycontactlabellist` + `(LinkedList)` 构造器；ContactLabelPb 类锚定唯一串 `UserLabelInfoList` 的字段读推导（WeKit `WeContactLabelApi`） | `modifyContactLabelList` 打日志后无操作 |
| 语音发送组件 | `MicroMsg.VoiceLogic` / `MicroMsg.SceneVoiceService` / `getAmrFullPath cost: ` 等值串组 + 路径工具结构定位（WeKit `WeMessageApi.sendVoice`）；setVoice/文件名生成等细粒度方法使用时按签名反射挑 | `sendVoice` 返回 false 并打明确日志 |

> 宿主防 ANR 约定：插件的 eval + `onLoad`/`onUnload` 全部在专用后台单线程（`WeBox-PluginLoader`）串行执行，设置页开关/导入、插件自调 `reloadPlugin()` 都只提交不等完成；消息回调仍在触发线程同步执行（防撤回靠它同步改消息），但只按 per-plugin 的 `dispatchLock` 串行——生命周期回调不共用这把锁：`onLoad` 在插件注册进分发表之前执行、天然与分发不可见，`onUnload` 先摘表再拿 `dispatchLock` 等在途分发排空。发送类 API（`sendText`/`insertSystemMsg`/`sendImage`/`sendVideo`/`sendQuoteMsg`/`sendEmoji`/`sendVoice`/`revokeMsg`，第三批起含 `sendLocation`/`sendShareCard`/`sendPat`/`sendMediaMsg`/`share*`/`verifyUser`/群成员管理/`modifyContactLabelList`）全部异步提交：调用线程只做参数校验与定位检查，「构造 NetScene / 查库组装 / 入队」统一在宿主发送线程（`WeBox-Sender`）执行，返回值 `true`/`1` 仅表示已提交，实际成败看日志（NetScene 构造会同步写库，微信启动期在调用线程上做会卡连接池，v10 曾因此 ANR）。ApiSmokeTest 自测只在微信主进程跑（子进程 `onLoad` 打一行跳过日志），且重测试推迟到加载约 30 秒后在插件自己的后台线程执行。

## API 兼容清单（BeanShell 脚本插件兼容，v1 核心子集）

全局变量：`hostContext`、`hostVerName`、`hostVerCode`、`hostVerClient`（空串）、`moduleVer`、`cacheDir`、`pluginDir`、`pluginId`、`pluginName`、`pluginAuthor`、`pluginVersion`、`pluginUpdateTime`、`myWxId`。

回调：`onLoad`、`onUnload`、`onHandleMsg(Object msgInfoBean)`、`onClickSendBtn(String)`、`onMemberChange(type, groupWxid, userWxid, userName)`、`onNewFriend(wxid, ticket, scene, JSONObject info)`、`onRecvPayMsg(payMsgBean)`（收款分发方法挂钩，payMsgBean 为 生态同名类 `me.hd.wauxv.data.bean.PayMsgBean`：username/displayName/fee/timestamp/status/statusDesc，字段按类型+声明顺序反射抓取，同 WeKit；第八批加 `payType` 字段恒为 `transfer`，与红包区分）、`onRecvRedPacket(redPacketBean)`（第八批：红包消息（type 436207665/469762097，同 WeKit `MessageType.isRedPacket`）额外分发，bean 为宿主自创 `me.hd.wauxv.data.bean.RedPacketBean`：msgId/talker/sender/sendId/nativeUrl/msgType/channelId/sceneId/wish（祝福语）/senderTitle/headImgUrl/payType=`redpacket`，解析口径同 WeKit `AutoOpenRedPackets`；金额不在消息 XML 内，bean 不含金额）、`onBindChatItem(view, msgInfoBean)`（第七批：聊天条目绑定回调，见下方 UI 界面（第七批）；高频主线程回调，不走分发锁，只许轻量 view 操作）、`openSettings`。

`msgInfoBean`（类名与 生态一致：`me.hd.wauxv.data.bean.MsgInfoBean`）：`getMsgId/getMsgSvrId/getType/getCreateTime/getTalker/getSendTalker/getSender/getContent/getMsgSource/getAtUserList`，`isText/isImage/isVoice/isVideo/isEmoji/isShareCard/isLocation/isApp/isVoip/isVoipVoice/isVoipVideo/isSystem/isRecalled/isLink/isTransfer/isRedBag/isVideoNumberVideo/isNote/isQuote/isPat/isFile`，`isSend/isGroupChat/isChatroom/isImChatroom/isOpenIM/isPrivateChat/isOfficialAccount/isAtMe/isAnnounceAll/isNotifyAll`，子结构 `getImageMsg/getQuoteMsg/getPatMsg/getFileMsg`。

全局方法（已实现）：

- 杂项：`log`、`toast`、`notify`、`delay`、`eval`、`loadJava`、`loadJar`、`loadDex`、`reloadPlugin`、`getTopActivity`
- 配置（PluginConfigMethod 全量）：`getString/putString`、`getStringSet/putStringSet`、`getBoolean/putBoolean`、`getInt/putInt`、`getFloat/putFloat`、`getLong/putLong`（存插件目录 `config.prop`）
- 消息：`sendText(talker, content)`（NetSceneSendMsg + NetSceneQueue，定位法同 WeKit `WeMessageApi`）、`insertSystemMsg(talker, content, createTimeMs)`（走 MsgInfoStorage 入库，返回 1/0 而非真实 msgId）、`sendImage(talker, path)`（ImgUpload 特性服务，同 WeKit `sendImage`；带 msgId/appId 的重载降级普通图片发送）、`sendVideo(talker, path)`（ImportMultiVideo 导入线程）、`sendQuoteMsg(talker, content, msgId)`（原生引用：MsgQuoteItem + type57 AppMessage + 引用关系补插）、`sendEmoji(talker, path[, msgId])`（EmojiMgrImpl 特性服务，同 WeKit `sendEmoji`；msgId 引用形态降级普通表情发送）、`sendVoice(talker, path[, durationSec])`（VoiceLogic 文件名生成 + voice2 路径 + setVoice 登记 + SceneVoiceService 启动，同 WeKit `sendVoice` 双路线）、`revokeMsg(msgId)`（NetSceneRevokeMsg 入队）、`sendLocation(talker, poiName, label, x, y, scale)` / `sendLocation(talker, JSONObject)`（约定 JSON 走 NetSceneSendMsg 通道生成 type=48，同 WeKit `sendLocation`；x=经度、y=纬度，坐标非法同步返回 false）、`sendShareCard(talker, wxid)`（约定 JSON 通道生成 type=42 名片，同 WeKit `sendShareCard`，certflag 沿用其魔数）、`sendPat(talker, pattedUser)`（PatMsgExtension 服务生成 Pair + NetSceneSendPat 入队，同 WeKit `sendPat`）、`queryHistoryMsg(talker, startTimeMs, isAsc, count)`（查 message 表，返回 MsgInfoBean 列表，count 夹在 1..500）。**以上发送类 API 均为异步提交**：返回值 `true`/`1` 仅表示已提交到宿主发送线程（`WeBox-Sender`），参数非法/目标未定位同步返回 `false`/`0`，实际成败看日志
- 联系人/群：`getFriendList()` / `getGroupList()`（返回 生态同名类 `me.hd.wauxv.data.bean.info.FriendInfo` / `GroupInfo`，数据查 rcontact/chatroom 表）、`getGroupMemberList(roomId)`（chatroom.memberlist）、`getGroupMemberCount(roomId)`（chatroom.memberCount 列，缺失退成员列表长度）、`getDisplayName(wxid)` / `getDisplayName(wxid, roomId)`（备注>昵称，群内名解析 roomdata）、`getFriendName(wxid[, roomId])`（综合名：群显示名>备注>昵称）、`getFriendDisplayName(wxid[, roomId])`（群显示名>昵称）、`getFriendNickName(wxid)`（rcontact.nickname）、`getFriendRemarkName(wxid)`（rcontact.conRemark）、`getAvatarUrl(username[, isBigHeadImg])`（img_flag 表，小图 reserved2 / 大图 reserved1，互为空时回退另一列）、`getOfficialList()`（rcontact 中 `gh_` 前缀，返回 FriendInfo）、`getContactLabelList()`（ContactLabel 表，返回 生态同名类 `me.hd.wauxv.data.bean.info.ContactLabelBean`）。注：生态文档与 WeKit 的 生态兼容层对 `getFriendName/getFriendDisplayName` 双参的参数序约定相反，宿主按「哪个参数以 @chatroom 结尾」自动识别，两种序都可用
- 媒体/分享（PluginMediaMsgMethod）：`sendMediaMsg(talker, mediaMessage, appId)`（参数须为宿主 opensdk 的 `WXMediaMessage`，经 AppMsgLogic 静态 shareFile 方法发送，同 WeKit `sendMediaMsg`）、`shareFile(talker, title, filePath, appId)`、`shareWebpage/shareVideo/shareMusic/shareMusicVideo/shareMiniProgram(talker, title, description, ..., thumbData, appId)`、`shareText(talker, text, appId)`（宿主反射组装 WXMediaMessage 后走同一发送方法，同 WeKit share* 家族）
- 联系人/群（第三批）：`getContactByLabelId(labelId)` / `getContactByLabelName(labelName)`（rcontact.contactLabelIds 匹配，同 WeKit `WeContactLabelApi`）、`modifyContactLabelList(username, labelName | labelNames)`（整表替换语义：标签名→ID 组装 ContactLabelPb + NetSceneModifyContactLabelList 入队，同 WeKit `modifyLabel`）、`verifyUser(wxid, ticket, scene[, privacy])`（NetSceneVerifyUser 入队，同 WeKit `verifyUser`）、`addChatroomMember/inviteChatroomMember(chatroomId, wxid | List[, reason])` / `delChatroomMember(chatroomId, wxid | List)`（三个 NetScene 入队，同 WeKit `WeGroupApi`；add 的 reason 映射构造器 sceneNote 参，invite 的构造器无 reason 槽位、非空时打日志忽略）
- 网络：`download(url, path, headerMap, callback)` / `download(url, path, headerMap, timeout, callback)`（异步 HttpURLConnection，回调 Consumer\<File>，失败传 null；timeout 语料口径为毫秒）、`get(url, headerMap[, timeout], callback)` / `post(url, paramMap, headerMap[, timeout], callback)`（异步 HttpURLConnection，回调 Consumer\<String>，IO 失败传 null；POST 默认表单编码、Content-Type 含 json 时按 JSON 发送；timeout 小数值按秒、大数值按毫秒，与 download 的启发式一致）
- 音频/杂项（第三批）：`getDuration(filePath)`（平台 MediaMetadataRetriever，毫秒；silk 私有格式解析不了，失败返回 0）、`uploadDeviceStep(step)`（DeviceStepManager 未混淆类反射调用，同 WeKit 兼容层；非正步数忽略）
- UI 界面（第五批）：菜单注入 `addChatItemMenuItem(title, icon, action)` / `addHomePopMenuItem(title, icon, action)` / `addConversationItemMenuItem(title, action)` 及回调 `onCreateChatItemMenu(msgInfoBean)` / `onCreateHomePopMenu()` / `onCreateConversationItemMenu(conversationBean)`（挂载点移植 WeKit `WeChatMessageContextMenuApi` / `WeHomeScreenPopupMenuApi` / `WeConversationContextMenuApi`：构建时分发创建回调收集登记项并注入微信真实菜单，点击时才回调 action；add* 只能在对应创建回调内调用、空标题忽略、同插件同次构建同名只留第一项，均按 生态文档；`conversationBean` 为 生态同名类 `me.hd.wauxv.data.bean.ConversationBean`；icon 参数按 生态现行行为统一用默认图标）；聊天输入框 `getInputText()` / `setInputText(text)`（捕获 ChatFooter 实例后遍历视图树读写 EditText，同 CurrentConversation 的已验证读法）；`getCurrentTalker()`（`getTargetTalker` 别名）
- 朋友圈（PluginSnsMethod，第四批）：`uploadText(content[, sdkId, sdkAppName])` / `uploadText(JSONObject)`、`uploadTextAndPicList(content, picPathList[, sdkId, sdkAppName])` / `uploadTextAndPicList(JSONObject)`（UploadPackHelper 组装：纯文字 typeFlag=2、图文 typeFlag=1，图文按 WeKit `postTextAndImages2` 用 snsMediaObj 的 (路径, 2) 构造组装列表，同 WeKit `WeMomentsApi`；内容为空/图片不存在同步返回 false）
- appmsg XML 变体（第四批）：`sendXmlMsg(talker, xml)`（WeKit 兼容层同名项：AppMessage 静态解析 + AppMsgLogic 静态发送，同 WeKit `sendXmlAppMsg`）、`sendCipherMsg(talker, title, content)`（type=1 + `|WA|` 前缀，正文转义，同 WeKit 模板）、`sendNoteMsg(talker, content)`（type=53 接龙，同 WeKit 模板）、`sendAppBrandMsg(talker, title, pagePath, ghName)`（type=33 小程序，同 WeKit 模板）；`sendText(talker, content, callback)` 三参形态（回调收到 Boolean「已提交」——生态文档称回调参数为服务端 msgId，但宿主发送通道拿不到 svrId，WeKit 兼容层同样回传 Boolean，这里与 WeKit 对齐）
- NetScene 直送（WeKit 兼容层额外项，非 生态文档）：`sendNetScene(scene)` / `addToQueue(scene)`（经 MMKernel 队列入队，同 verifyUser 通道；null 忽略）
- UI 界面扩容（第六批）：页面打开 `openChat(talker)` / `openContactInfo(wxid)` / `openContactSettings(wxid)` / `openUserMoments(wxid)`（类名与 extra 移植 WeKit `WeApi`：ChattingUI+Chat_User、ContactInfoUI/ProfileSettingUI+Contact_User、SnsUserUI+sns_userName）、`openMoments()` / `openScan()` / `openWeChatSettings()` / `openFavorites()` / `openFinder()` / `openAddFriends()`（类名出自 WeKit FAB 预设与 HomeSidePanelActions）、`openActivity(className[, extrasMap])`（自创通用打开：任意微信内部页面显式组件 + String extras）；当前界面查询 `getCurrentActivity()` / `isInChat()` / `getCurrentPage()` / `isForeground()`（hook Activity 生命周期跟踪微信当前 Activity，弱引用）；对话框 `showDialog(title, content, onOk, onCancel)`（优先微信 MMAlert，同 WeKit `WeAlertDialogApi` 结构，退回系统 AlertDialog）、`showConfirmDialog(title, content, callback<Boolean>)`、`showInputDialog(title, hint, callback<String>)`（系统 AlertDialog，取消回传 null；回调均经 PluginHost 在 dispatchLock 内分发）；会话 UI 状态 `setConversationTop(talker, top)` / `isConversationTop(talker)` / `markConversationRead(talker)` / `markAllConversationsRead()`（ConversationStorage 原生方法，同 WeKit `WeConversationApi`，主线程执行）、`setConversationDnd(talker, dnd)`（仅非群：ContactStorageLogic 静态 oplog 方法对，同 WeKit；群聊免打扰走另一套 oplog 未实现，返回 false）、`isConversationDnd(talker)`（存储层读：非群 rcontact.type 512 位、群 lvbuff 的 ChatRoomNotify 字段，同 WeKit `isDnd`）；自创只读项 `getUnreadCount(talker)` / `getTotalUnreadCount()`（查 rconversation.unReadCount）、`getChatInfo(talker)`（打包返回 username/displayName/isGroup/memberCount/unreadCount/isTop/isDnd 的 Map）
- UI 界面（第七批，聊天界面家族）：条目绑定回调 `onBindChatItem(view, msgInfoBean)`（挂载点移植 WeKit `WeChatMessageViewApi`：hookAfter MvvmChattingItem 的 onBindView，根 View 取自 holder 父类链的 View 字段、消息经 ChattingDataAdapter.getItem(位置) 解出，bean 与 `onHandleMsg` 同为 `MsgInfoBean`；宿主先探测插件是否声明该回调，无人声明时挂载层零开销跳过；分发在主线程且**不走 dispatchLock**（滚动高频路径，持锁会卡列表），回调契约：只许轻量 view 操作（改文本/显隐/挂子 View），禁止查库/网络/同步发送，异常由宿主吞掉并节流打日志；内置示范插件 `plugins/ChatTimeTag` 用它实现「头像下显示时间」：头像 ImageView 按尺寸启发式定位，时间 TextView 按 item view 的 tag 缓存复用、重绑只更新文本）；补项 `openChatroomInfo(talker)`（ChatroomInfoUI + RoomInfo_Id，类名同 WeKit `WeContactPrefsScreenApi` 编译期引用、extra 为微信页面间传群 id 的标准键；空/非群 id 返回 false）、`openSnsPost()`（SnsUploadUI 编辑页，同 WeKit `WeMomentsApi` 类名）、`getCurrentChatInfo()`（自创打包：`getChatInfo(getTargetTalker())`，不在聊天页返回 null）、`showKeyboard()` / `hideKeyboard()`（已捕获 ChatFooter 输入框 + InputMethodManager，主线程执行，不在聊天页返回 false）
- 批发扩容（第八批）：会话列表 `getConversationList()` / `getTopConversations()` / `searchConversation(keyword)`（rconversation LEFT JOIN rcontact 一次查回：username/displayName/unreadCount/muteUnreadCount/conversationTime/content/msgType/isSend/isGroup/isDnd/isTop，免打扰判定同 WeKit `getConversationUnreadStates`：群解析 lvbuff 的 ChatRoomNotify、非群读 rcontact.type 512 位）、`deleteConversation(talker)`（ConversationStorage 原生 delChatContact，同 WeKit `WeConversationApi`，删会话不删记录，主线程同步）；主页 tab `switchToTab(index | name)`（LauncherUI 内 WxViewPager 反射 setCurrentItem，同 WeKit `ReplaceNavigationBar` 的 tab 证据；序号 0 微信 / 1 通讯录 / 2 发现 / 3 我，name 亦可传中文名）；聊天界面 `clickSendButton()`（DFS 已捕获 ChatFooter 找文本为「发送」的按钮 performClick，走微信原生发送监听；找不到返回 false）、`sendInputContent()`（读输入框 → 宿主 sendText 通道发出 → 清空输入框）、`getChatTitle()`（聊天页标题栏文本启发式：decorView 里与显示名一致的 TextView，群标题带 (人数) 后缀按前缀匹配，拿不到回退显示名）；个人 `getSelfInfo()`（打包 wxid/alias/nickname/avatarUrl/gender（1 男 2 女 0 未设置）/signature/country/province/city，资料键同 WeKit `SelfProfileField`：昵称 4、性别 12290、签名 12291、国家 12324、省 12293、市 12292，走 ConfigStorage）、`openSelfInfo()`（setting_new 容器 CommonSettingsUI + key_config_item=SettingGroup_Main_PersonalInfo，同 WeKit `HomeSidePanelState`；失败回退旧版 SettingsPersonalInfoUI）、`openMyQrCode()`（ColorfulSelfQRCodeUI，同 WeKit `CenterProfileCard`）、`openShopping()`（MallIndexUIv2，同 WeKit FAB 预设）、`openMomentsMsg()`（SnsMsgUIWithAll 朋友圈互动消息页，同 WeKit `WeMomentsApi`）；通讯录 `searchContact(keyword)`（昵称/备注/wxid/微信号 LIKE 模糊查，返回 FriendInfo 列表）、`getFriendInfo(wxid)`、`getContactCount()`、`getBlackList()`（rcontact.type 黑名单位，即好友过滤排除的 8 位）、`getNewFriendList()`（fmessage_msginfo 申请表：fromusername/ticket/scene/content，只读尽力解析）、`openAddressBook()`（通讯录是主页 tab 非独立 Activity，等价 `switchToTab(1)`）；按 id 查消息 `getMessageById(msgId)` / `getMessageBySvrId(svrId)`（message 表单查，返回 MsgInfoBean）；红包只读 `getRedPacketInfo(msgId)`（按 msgId 查消息并解析 XML 打包 Map：sendId/nativeUrl/msgType/channelId/sceneId/wish/senderTitle/headImgUrl/isRedPacket，**无金额**）；系统工具（标准 Android API，不依赖微信内部类）`showToast(text)`（无插件前缀，区别于带前缀的 `toast`）、`getClipboardText()` / `setClipboardText(text)`、`vibrate(ms)`、`saveImageToGallery(path)`（MediaStore 存 Pictures/WeBox，需 Android 10+）、`getDeviceModel()` / `getAndroidVersion()`（Build 直读）、`getWeChatVersionName()`、`openUrl(url)`（ACTION_VIEW 拉系统浏览器，仅 http/https）
- 红包打开（第八批，⚠️ 风险项）：`openRedPacket(msgId)`——按 WeKit `AutoOpenRedPackets` 的「点击领取」模式打开宿主领取页（DexKit 以宿主特征串 `LuckyMoneyNotHookReceiveUI` 定位领取页类，extras：key_native_url/key_username/key_way=1/KEY_HOME_PAGE_CLS），**只打开页面，「开」由用户自己点，宿主不发任何领取/拆包网络请求**；但自动打开红包领取页本身属敏感自动化行为，**存在被微信风控/封号的风险**，请谨慎使用
- @ 发送修复（第八批扫尾）：`sendText` 正文里的 `[AtWx=wxid]` / `[AtWx=notify@all]` 标记（生态文档语法）现真正生效——标记从可见文本剥离并替换为 @显示名，目标 wxid 列表经 NetSceneSendMsg 构造器第 6 参 msgsource 的 `<atuserlist>` 下发（构造器证据同 WeKit `WeMessageApi`）；仅 5 参构造器可用时降级为纯文本 @提及并打日志
- 批发扩容（第九批）：系统/设备 `getBatteryLevel()` / `isCharging()` / `getNetworkType()`（wifi/mobile/none/other）/ `isScreenOn()` / `restartWeChat()`（AlarmManager 挂拉起 PendingIntent + 杀本进程，标准 API）/ `openAppDetailSettings()`（系统应用详情页）；联系人全字段 `getContactInfo(wxid)`（rcontact 全列 + img_flag 双头像打包 Map，列口径同 WeKit `WeDatabaseApi.CONTACT_FIELDS` 与本工程既有查询）；群详情 `getChatroomInfo(chatroomId)`（chatroom 表 roomowner/chatroomnotice/chatroomnoticePublishTime/chatroomnoticeEditor，SQL 同 WeKit `GroupData`，群名 join rcontact、人数 memberCount 列）；朋友圈本地查询 `getSnsList(limit)` / `getSnsById(snsId)`（SnsInfo 表在独立 SNS 库 SnsMicroMsg.db，主库句柄查不到——句柄由 DbCapture 截获 SnsInfo/SnsComment 写事件的连接，路线同旧 WeChatKit 朋友圈防删的表名拦截；列口径 snsId/userName/createTime/type/sourceType/content 出自 WeKit `AutoLikeMoments`/`AntiMomentsDelete`；createTime 为秒；**content 是 TimeLineObject 的 protobuf 字节、非 XML**，返回 UTF-8 解码的尽力可读串；连接未截获时返回空/null 并打真实原因）；插件文件 `getPluginDir()` / `readPluginFile(name)` / `writePluginFile(name, text)`（限插件自己目录内，宿主 canonical 越界校验拒绝 `../` 逃逸）；界面美化回调 `onBindConversationItem(view, conversationBean)`（会话列表绑定点定位同 WeKit `WeConversationListViewApi`：MvvmConversationAdapter 的 getView 主路径 + ConversationWithCacheAdapter 旧版备选 + 8.0.78 起的 RecyclerView 适配器绑定方法，会话实体经适配器 getItem 取、包装成 ConversationBean）/ `onProfilePage(view)`（`com.tencent.mm.ui.MoreTabUI.onViewCreated`，字面类名同 SettingsInjector 的挂载口径，证据出自 WeKit `HideMeTabPageItems`），分发模型同 `onBindChatItem`（主线程轻量、不走 dispatchLock、无声明零开销），配套 `isNightMode()`；插件整页界面托管：插件定义 `onCreatePage()` 返回 View 或 `buildPage(container)`（扫描期源码判定），管理页点「设置」优先打开宿主的大号液态玻璃托管页（标题栏 + 关闭、约 92%×85%），构建失败回退 `openSettings()`；ChatTimeTag 设置页已抽 `buildSettingsView(ctx)` 双路共用并加 `onCreatePage()` 演示
- 诊断（非兼容 API）：`getImgFlagRaw(username)`（img_flag 的 reserved1/reserved2 原始值，供排查头像问题）
- 身份：`getTargetTalker`（hook ChatFooter.setUserName，同 WeKit `WeCurrentConversationApi`）、`getLoginWxid`（MMKernel→ConfigStorage 键 2）、`getLoginAlias`（ConfigStorage 键 42 自定义微信号，无则回退 wxid）
- DexKit：`findClassList(usingStrings)`、`findMemberList(usingStrings)`（只含方法，不含构造器）
- Hook：`hookBefore/hookAfter/hookReplace(member, callback)`、`unhook(handle)`（回调为 `java.util.function.Consumer/Function`）
- 反射：`firstMethod/firstConstructor/firstField`、`invokeMethod` 全重载、`createInstance`、`getField/setField`

未实现/桩（不硬凑，需要时按 生态文档扩展宿主）：

- 消息：图片/表情引用（sendImage/sendEmoji 的 msgId 重载仅降级发送）
- 图片下载：`downloadImg`（两形态均为**日志桩**：生态语义是 CDN 拉 aes 加密原图并解密，WeKit 兼容层亦只是占位，无实证路线）
- 音频转换：`mp3ToSilk/silkToMp3`（**桩，返回 -1**：silk 编解码需专用原生库，WeKit 靠其自带 JNI 库，宿主未集成）
- 联系人/群：`getGroupMemberDisplayName/getGroupNickName`（生态文档无此二名，为 WeKit 自有命名；宿主以 生态文档的 `getFriendDisplayName(wxid, roomId)` 群内形态对应）
- 朋友圈：`uploadPic`（文档无此名、WeKit 亦无；图文走 `uploadTextAndPicList`）
- `compileSnapshot/evalSnapshot`（**日志桩**：生态快照 `.bshs` 是其闭源引擎的私有格式，宿主 BeanShell 无快照能力，WeKit 的快照反编译亦依赖其私有密钥，无兼容路线）
- 第八批跳过（无落地证据，不硬编类名）：`openSearch` / `getTabBadge`（WeKit 无全局搜索页与 tab 角标证据）、`openChatSearch` / `openChatFiles` / `scrollChatToTop` / `scrollChatToBottom` / `openEmojiPanel`（8.0.80 聊天页类与面板方法无实证）、`openWallet`（仅有收付款码页 WalletOfflineCoinPurseUI 证据，非钱包主页）、设置子页 `openAccountSecurity` / `openPrivacySettings` / `openGeneralSettings` / `openNotificationSettings` / `openAboutPage`（setting_new 子页是容器内 fragment，无独立 Activity 实证）、`openNewFriends`（FMessageConversationUI 无 WeKit 证据）、`openMiniProgramPanel` / `openNearby` / `openGames` / `openLive` / `openListen`（类名无实证）、朋友圈 `getMomentsUnreadCount` / `getMyMomentsCount`（互动通知与 SnsInfo 在独立 Sns 库，宿主未接）、`sendSnsLike` / `sendSnsComment`（需 SnsCore 服务链 + SnsInfoStorage + 点赞/评论场景，宿主未接）、视频号 `openFinderHome` / `openFinderSearch`（与既有 `openFinder` 区分不开 / 无实证）
- 第九批跳过：`setFriendRemark`（备注必须走微信存储层更新，宿主未定位联系人存储对象、WeKit/WeChatKit 均无参考路线；直写 rcontact 表会被存储层缓存覆盖且不同步服务器，禁止）、`getFavoritesList`（收藏走 WCDB ORM builder 查询、无原始 SQL 证据，表名与所在库均无实证——WeKit 对收藏只能在 FavoriteAdapter 的 UI 列表层拦截，无查询路线可移植）、`onBindSnsItem`（朋友圈时间线适配器的条目绑定方法在 WeKit/WeChatKit 均无定位证据——WeKit 的朋友圈条目处理都从其他 hook 拿到的 View 里反解 SnsInfo，从不挂适配器绑定点，不硬凑）

## ⚠️ BeanShell 方言差异与自动预处理

既有生态的官方运行时是**魔改 BeanShell**，支持 Java lambda、`${}` 字符串插值、`{...}` 集合字面量等语法糖；本宿主用**原版 BeanShell 2.0b6**，原生不支持这些写法。为此宿主在插件加载路径（`main.java`、`loadJava` 的每个文件、脚本内 `eval`）加了一层源码预处理器 `DialectPreprocessor`，执行前先做保守转换：

**已自动处理**

- `${expr}` 字符串插值 → `"..." + (expr) + "..."` 拼接。支持一个字符串里多个插值、表达式内嵌套引号/大括号；`$` 后不是 `{` 时不动；生态的 `\$` 转义还原为字面 `$`。
- 常见 lambda → 生成脚本类后替换为 `new` 实例。覆盖 0–4 个参数、表达式体与块体、作为方法实参或赋值表达式出现的形态。接口按形态推断：无值返回 → `Runnable`/`Consumer`/`BiConsumer`/`ScriptConsumer3`/`ScriptConsumer4`，块体顶层有 `return <值>;` → `Supplier`/`Function`/`BiFunction`/`ScriptFn3`/`ScriptFn4`（java.util.function 只到 2 参数，3/4 参数由宿主 `plugin` 包的 Script* 接口兜底；正好对上本宿主 `delay`/`hookAfter`/`hookReplace` 的回调类型）。
- **Android 监听器 SAM**：lambda 若是已知监听器 setter 的实参（`setOnClickListener`、`setPositiveButton/NegativeButton/NeutralButton`、`setOnItemClickListener`、`setOnCheckedChangeListener`、`setOnPreparedListener`、`setOnCompletionListener`、`setOnErrorListener`），生成实现该 SAM 接口的脚本类（参数类型与接口精确一致——bsh 脚本类实现接口不接受 Object 参数顶替具体类型），如 `(pp, w, e) -> { ...; return true; }` 可直接挂到 `MediaPlayer.setOnErrorListener`。
- **lambda 捕获**：lambda 体引用的外层**局部变量**（所在脚本方法的局部变量/形参）与 `this` 会被静态分析出来，作为生成类的构造参数存入同名字段，体代码不变即可访问。按值捕获：体内改字段不回写外层变量（与 Java effectively-final 限制同义）。脚本全局变量/函数不捕获，仍走 namespace 实时查找。
- 方法引用 `Type::name` / `obj::name` → 改写为宿主 `MethodRefs` 工厂调用，返回的适配器同时实现 `Runnable`/`Supplier`/`Consumer`/`BiConsumer`/`Function`/`ScriptConsumer3/4`/`ScriptFn3/4`，调用时按参数个数反射分发（类名形态先静态方法、后未绑定实例方法；单段类名按 `java.lang` 补全）。未含 `BiFunction`（与 `Function.andThen` 在 JVM 上签名冲突），2 参数带返回值的方法引用请改写成等价 lambda。
- `{...}` 集合字面量：只在能明确判断是表达式位置（方法实参、赋值右侧、`return` 后、括号内等）且内容不含语句时转换。无顶层冒号 → `new ArrayList(Arrays.asList(new Object[]{...}))`（生态语义为 List，如 `findMemberList({"a", "b"})`）；元素全是 `k: v` → `ScriptCollections.mapOf(...)` 组装 `LinkedHashMap`。带类型数组初始化（`String[] a = {...}`）、代码块、switch 块不碰。
- **泛型擦除**：`List<String>`、`Map<String, List<Integer>>`、`new HashMap<>()` 等的 `<...>` 在保守条件下整体置空（左邻首字母大写的类型名、尖括号内只含类型字符、其后是变量名或括号等）——bsh 2.0b6 没有泛型语法，运行时本就按擦除处理，语义一致。
- **参数位 `final` / `val` / 注解剥离**：形参、for-each 变量前的 `final`（bsh 只在局部声明处认 final）、个别作者的 Kotlin 风 `val name = ...` 声明、`@Override` 等注解（bsh 无注解语法，脚本里无语义），均按 token 位置判据剥离。
- **脚本类 `implements java.util.function.*` 改写**：bsh 2.0b6 在 Android 上生成实现带 default 方法接口的脚本类会加载失败（`can't load this type of class file`，附带插件 AntiRecall 的 `RecallCallback implements Consumer` 即中招）。implements 列表里的函数式接口（全限定名，或 `import java.util.function.X` / 通配导入的短名；含泛型形态）改写为无默认方法的 Script* 镜像接口（`ScriptConsumer`/`ScriptBiConsumer`/`ScriptSupplier`/`ScriptFunction`/`ScriptBiFunction`/`ScriptPredicate`/`ScriptBiPredicate`，`UnaryOperator`→`ScriptFunction`、`BinaryOperator`→`ScriptBiFunction`），同时把该类 SAM 实现方法提升为 `public`（脚本常省略 public，bsh 生成的包私有方法不构成接口实现）。桥接层 `hookBefore/hookAfter/hookReplace` 经 `ScriptAdapters` 把 Script* 实例包装回真 `Consumer`/`Function` 分发，脚本侧无感知。
- **varargs 展开调用**：原版 BeanShell 没有 varargs 调用语义——展开形态（`Arrays.asList(a, b)`、`String.format(fmt, a, b)`）与空尾参形态（`method.invoke(obj)`、`clazz.getMethod("x")`）都会直接报 method not found，只有传数组的形态能调。本 pass 把已知 varargs 方法的这两类调用自动改写为数组形态（`new Object[]{...}` / `new Class[]{...}` / 空数组补尾参）：`Arrays.asList`、`String.format`（含 `Locale` 形态）、`Objects.hash`、任意接收者的反射 `invoke` 与 `getMethod/getDeclaredMethod/getConstructor/getDeclaredConstructor`、`XposedHelpers` 的 `callMethod/callStaticMethod/newInstance/findAndHookMethod/findAndHookConstructor`。已传数组的形态（数组字面量、类型已知的数组变量、`.split(...)` 结果）不动；单尾参的变量类型经全文件声明/赋值推断判定，拿不准就跳过并在转换日志里计数（`varargsSkipped`）。
- 开关：模块设置页「脚本方言兼容」（`feat_dialect_preprocess`，默认开）。关掉后源码完全直通。

**安全兜底**

- 源码里没有方言写法时预处理输出与原文逐字一致，普通插件零影响（附带的防撤回插件就是纯原版语法，走直通）。
- 转换后源码执行失败时，自动回退原始源码再执行一遍；预处理自身异常也回退原文。不会出现「本来能跑的插件被预处理搞挂」。
- 转不了的 lambda **保持原样**，并在 LSPosed 日志里打 warning 说明行号与原因，格式：
  `[WeBox] [W] DialectPreprocessor: [<插件id>/main.java] 第 N 行:lambda 未转换(原因),保留原样`。
  转换成功的插件会有一条汇总日志：`已转换 插值×a lambda×b 方法引用×c 集合字面量×d 捕获变量×e 泛型×f 修饰×g`。排查插件加载问题先看这两类日志。

**仍不支持（保持原样，多半仍会解析失败，需要手动改插件）**

- 5 个及以上参数的 lambda（没有对应的函数接口）；
- lambda 体内直接引用 `super`（生成类里语义会变，主动跳过）；体内**既定义类又引用 `this`** 的也会跳过（`this` 捕获会串义）；
- 表达式体 lambda 用作带返回值的接口（如 `x -> x + 1` 传给 `Function`）：无从静态判断目标接口，一律按 `Consumer` 处理、返回值丢弃；块体写 `return` 的不受影响；
- lambda 传给表外 Android SAM 接口（如各种自定义 Listener）：生成的函数接口类与 SAM 类型不匹配，运行期会报错；已知监听器 setter 见上文 SAM 表；
- 方法引用中接收者是复杂表达式的形态（如 `foo().bar::baz`）、`this::name`；
- 捕获分析是保守的启发式：同名局部变量与脚本方法重名、跨方法同名局部等极端情况可能误判，转换后执行失败会自动回退原始源码（见「安全兜底」）。

附带的防撤回插件按原版语法编写，可作手动改造参照。

## 构建

本机无 Android SDK，构建走 GitHub Actions（`.github/workflows/build-apk.yml`，与 WeChatKit 同款流程）：

1. 把本目录推到一个 GitHub 仓库（本仓库当前为本地脚手架，未建远程）；
2. push 到 master/main 或手动 workflow_dispatch 即出 `webox-debug` / `webox-release` 两个 artifact；
3. 注意：仓库里**没有 gradlew 与 gradle-wrapper.jar 二进制**，workflow 会在缺失时用 Gradle 8.2 现场生成 wrapper；本地有 SDK 时也可先 `gradle wrapper --gradle-version 8.2` 生成后一并提交；
4. release 用 debug 签名（个人自用），不开混淆（BeanShell 按名反射，混淆必坏）；
5. AGP 8.2.2 / Kotlin 1.9.22 / JDK 17 / compileSdk 34 / minSdk 26。

## 参考与致谢

- [Ujhhgtg/WeKit](https://github.com/Ujhhgtg/WeKit)：DexKit 定位串与拦截/发送思路的主要来源（XmlParser 定位、MsgInfoStorage 入库分发点、NetSceneSendMsg 构造与入队、ChatFooter.setUserName、MMKernel 存储链、防撤回的 XmlParser 拦截法）。本项目的宿主代码为独立实现，仅借鉴其公开的定位特征与方法路径。
- 工程配置（Gradle 版本目录、Actions 构建流程）参考了用户旧项目 WeChatKit 的现成配置；其功能代码未被采用。
