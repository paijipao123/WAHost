// ============================================================
// API 扩容第一批冒烟自测插件(验证用,不提供实际功能)
//
// 目的:逐个调用 API 扩容第一批的新接口并把结果打进宿主日志,
// 装机后看 LSPosed 日志([WeBox] 前缀,搜 ApiSmokeTest)即可验全套:
//   身份:getLoginWxid / getLoginAlias(不再是空串桩)
//   联系人:getFriendList / getGroupList / getGroupMemberList /
//          getDisplayName(单参+群内双参),且 FriendInfo/GroupInfo
//          按 生态的类名 import 后强转可用
//   网络:download(异步回调,下百度首页到 cacheDir)
//   发送:sendImage 给 filehelper 发一张本地生成的 1x1 PNG;
//        sendVideo 只测参数校验(文件不存在应返回 false,真视频
//        发送请放一个真实 mp4 到 cacheDir 后手动调用验证);
//        sendQuoteMsg / revokeMsg 在 onHandleMsg 里拿自己刚发的
//        ping 文本的 msgId 做引用+撤回(只动 filehelper,无害)
// 第二批追加:
//   名字家族:getFriendName(单参+群内双参)/ getFriendDisplayName
//        (单参+群内双参)/ getFriendNickName / getFriendRemarkName
//        —— 只打结果日志,样本取好友列表首项与群成员首项
//   getGroupMemberCount / getAvatarUrl(小图+大图)/
//        getOfficialList / getContactLabelList —— 数量+首项样本
//   sendEmoji / sendVoice —— 只测参数校验(文件不存在应返回
//        false);真发送需真实表情文件 / silk 文件手测
// 第三批追加:
//   头像修正:getAvatarUrl 改拿第一个真实好友(排除 filehelper 与
//        gh_ 公众号)测,并打 img_flag 的 reserved1/reserved2 原始值
//        (getImgFlagRaw),区分「本就无头像数据」与「查询有误」
//   sendLocation / sendShareCard / sendPat / sendMediaMsg /
//        shareFile / shareWebpage —— 只测参数校验(空 talker / 空
//        目标 / 坐标非法 / 参数类型不对 → false),绝不真发
//   verifyUser / addChatroomMember / inviteChatroomMember /
//        delChatroomMember / modifyContactLabelList —— 只用空
//        roomId / 空 wxid 调用(宿主应忽略),不真操作任何群和好友
//   getContactByLabelId / getContactByLabelName / queryHistoryMsg
//        —— 只打结果数量日志
//   get / post —— 回调里打一行;getDuration / mp3ToSilk /
//        silkToMp3 / uploadDeviceStep(0) / downloadImg —— 校验与
//        桩行为(时长 0、转换 -1、步数 0 被忽略、下载图仅日志)
// 第四批(宿主扫尾批):
//   uploadText —— 只测参数校验(空内容 / 空 JSONObject → false),
//        绝不真发朋友圈
//   uploadTextAndPicList —— 图片不存在(String / List / JSONObject
//        三种入参)→ false
//   sendXmlMsg / sendCipherMsg / sendNoteMsg / sendAppBrandMsg ——
//        空 talker → false
//   sendText 三参形态 —— 回调应收到 Boolean(已提交)
//   compileSnapshot / evalSnapshot —— 桩调用一次
//        (宿主打「未实现」日志即可,不应抛异常)
//   sendNetScene(null) / addToQueue(null) —— 应被忽略
// 第五批(UI 界面家族):
//   三个菜单创建回调 onCreateChatItemMenu / onCreateHomePopMenu /
//        onCreateConversationItemMenu —— 各登记一个「冒烟测试项」
//        菜单项,点击回调只打日志;真机手测:长按任意消息 / 主页
//        右上角 + / 长按会话列表,菜单里应出现该项,点它日志里
//        应有「菜单项被点击」。runSmokeTests 里在回调外直调
//        add* 应被宿主忽略并打日志(生态语义)
//   getInputText / setInputText —— 读当前输入框再把原值写回
//        (无害往返),不在聊天页时读到空串属正常
//   getCurrentTalker —— getTargetTalker 别名,只打日志
// 第九批(系统/联系人/群/朋友圈/插件文件):
//   getBatteryLevel / isCharging / getNetworkType / isScreenOn
//        —— 只读直调打值
//   restartWeChat —— 绝不调用(会真的杀掉微信进程);
//   openAppDetailSettings —— 绝不调用(会真的跳系统设置页)
//   getContactInfo / getChatroomInfo —— 只读直调(样本=filehelper
//        与群列表首项),空参应返回 null
//   getSnsList / getSnsById —— 只读直调;SNS 库连接未捕获时
//        getSnsList 返回空列表属正常(先打开一次朋友圈让微信
//        写 SnsInfo 后重启微信再看),getSnsById(0) 应为 null
//   getPluginDir / writePluginFile / readPluginFile —— 只写自己
//        目录内的 smoke_b9.txt 再读回校验;../info.prop 越界读
//        应被宿主拒绝返回空串
// 第九批 G(界面美化回调):
//   onBindConversationItem(view, conversationBean) —— 只统计
//        触发次数并打前 3 次日志,绝不修改 view;真机手测:回微信
//        主页滚动会话列表,日志里应有触发行
//   onProfilePage(view) —— 同上,只计数;真机手测:切到「我」页,
//        日志里应有触发行
// 第十批(开放性批发:开放 SQL / 联系人&消息&SNS&会话只读扩展 /
//   系统进程扩展 / Intent 逃生舱 / 工具箱 / 宿主协作):
//   querySql —— 查 sqlite_master 计数(只读真调);DELETE 语句
//        应被宿主只读校验拒绝返回空列表
//   querySnsSql —— 同上查 SNS 库(SNS 连接未捕获时为空属正常)
//   联系人扩展 —— contactExists / getContactType / isFriend /
//        isBlacklisted / getGroupCount / getOfficialCount /
//        getFriendRequestCount / getGroupsOfMember / getCommonGroups
//        只读直调打值/数量
//   消息查询 —— countMessages / countAllMessages /
//        countMessagesByType / countMessagesToday / searchMessages /
//        getLatestMessage / getImageMessages / getMsgImgPath(-1)
//        只读直调
//   朋友圈扩展 —— getSnsCount / getSnsCountByUser /
//        getSnsAuthorList / getSnsSince 只读直调(SNS 未捕获时
//        计数为 -1/0、列表为空属正常)
//   会话状态 —— getMuteUnreadTotal / getUnreadConversationCount /
//        getTotalConversationCount / getAtMeConversationList /
//        getDndConversationList / getConversationLastTime 只读直调
//   系统扩展 —— 屏幕四项 / getLocaleLanguage / getTimeZoneId /
//        isPackageInstalled / getWeChatVersionCode / 内存两项 /
//        存储两项 / getBatteryTemperature / getBatteryVoltage /
//        getUptimeMillis / getProcessName / isMainProcess /
//        getMyPid / getModuleVersion 只读直调
//   Intent 逃生舱 —— startActivity / sendIntent / openScheme
//        只测空参/非法参校验(→ false),绝不真开任何页面
//   工具箱 —— textMd5 长度校验 / base64 与 url 往返一致性 /
//        fileMd5 与 base64EncodeFile 对第九批写的 smoke_b9.txt
//        只读校验 / parseJson+toJson 往返 / formatTime /
//        randomUUID / getCurrentTimeMillis / readTextFile /
//        listDir / fileExists 等只读项;zip / unzip /
//        compressImage / writeTextFile 等真写文件的只列手测项,
//        冒烟不调用
//   宿主协作 —— setSharedValue/getSharedValue/removeSharedValue
//        往返(测试键,验完即删,不留痕);broadcastToPlugins 发
//        一条 smoke_ping(其他插件未定义该回调时无副作用);
//        callPluginMethod 调自己的 smokeEcho 验返回值;
//        isChatroom / isOfficialAccount / isSelfWxid 纯计算直调;
//        unloadSelf / openPluginSettings 绝不调用(会真卸载自己 /
//        真开设置面板)
//   新回调 —— onPluginBroadcast / onClipboardChange /
//        onScreenOn / onScreenOff / onNetworkChange /
//        onBatteryChange:只计数打前 3 次日志;真机手测:复制一段
//        文本 / 灭屏亮屏 / 开关飞行模式,日志里应有触发行
// 第十一批(朋友圈防删除归档 + 媒体解析):
//   getDeletedSnsList / getDeletedSnsById / getDeletedSnsComments
//        —— 只读直调打计数;isSnsArchiveEnabled 只读打值;
//        clearDeletedSns / setSnsArchiveEnabled 是写侧,冒烟不调用
//   getSnsMediaList / getSnsDetail —— 对最新一条活朋友圈试解
//        (SNS 连接未捕获/无样本时跳过属正常)
//   新回调 —— onSnsDelete / onSnsCommentDelete:只计数打前 3 次;
//        真机手测:让好友发圈再删 / 删评论,日志里应有触发行
// 第十二批(朋友圈全量缓存,WA 式):
//   getCachedSnsCount / getCachedSnsList / getCachedSnsById
//        —— 只读直调打计数(样本里数 deleted 标记);
//        clearSnsCache 是写侧,冒烟不调用
//   真机手测:刷一会儿朋友圈后重进微信触发冒烟,getCachedSnsCount
//        应 > 0;删掉一条已缓存的圈,样本 deleted 计数应增加
// 第七批(聊天界面家族):
//   onBindChatItem(view, msgInfoBean) —— 只统计触发次数并打前
//        3 次日志,绝不修改 view(条目装饰效果由 ChatTimeTag
//        插件在真机验证);真机手测:进任意聊天页滚动,日志里
//        应有触发行
//   openChatroomInfo —— 只测校验(空 talker / 非群 id → false),
//        绝不用真群 id 调用(会真的打开群信息页)
//   getCurrentChatInfo —— 只读直调(不在聊天页时为 null 属正常)
//   openSnsPost / showKeyboard / hideKeyboard —— 都会扰动当前
//        界面(打开编辑页 / 弹收键盘),冒烟不调用,真机手测
// 任一项 FAIL 或 size=-1 即该接口在真机没通,结合宿主侧
// WeChatContacts / WeChatMediaSender 的日志行定位。
// 只在微信主进程跑(子进程 onLoad 打一行「跳过自测」即返回);
// 宿主的 eval+onLoad 在专用后台加载线程上执行,不会堵微信主线程。
// onLoad 只同步验身份项(轻量);联系人查询/发图/download 等重测试
// 推迟约 30 秒后在插件自己的后台线程上跑,避开微信启动期数据库
// 连接池最紧张的时段(启动期同步发消息曾引发 ANR)。不走宿主 delay:
// 它的回调落在微信主线程,重测试不能在主线程执行。
// 验证完可直接删除/停用本插件。
// ============================================================

import me.hd.wauxv.data.bean.info.FriendInfo;
import me.hd.wauxv.data.bean.info.GroupInfo;

boolean quoteRevokeTried = false;

// 当前进程名(读 /proc/self/cmdline 第一段):微信主进程恰为
// "com.tencent.mm",子进程都是 "com.tencent.mm:xxx" 形态。
String currentProcessName() {
    try {
        java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline");
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) > 0) {
            sb.append((char) b);
        }
        in.close();
        return sb.toString().trim();
    } catch (Throwable e) {
        return "";
    }
}

// 重测试推迟时长(毫秒):避开微信启动期连接池最紧张的时段。
// 桌面冒烟驱动会把系统属性 webox.smoke.delayMs 置 0 以便快速验证。
long smokeDelayMs() {
    try {
        String v = java.lang.System.getProperty("webox.smoke.delayMs");
        if (v != null && v.length() > 0) return Long.parseLong(v);
    } catch (Throwable e) {}
    return 30000L;
}

// 延迟执行体:睡满 smokeDelayMs 后在自己的线程上跑重测试。
// 用脚本对象充当 Runnable(与 AntiRecall 的回调对象同一形态:经 bsh 的
// getInterface 生成 JDK Proxy 回调脚本方法,真机可用)。
makeDelayedRunner() {
    run() {
        try { Thread.sleep(smokeDelayMs()); } catch (Throwable e) {}
        runSmokeTests();
    }
    return this;
}

void onLoad() {
    // 只在微信主进程真正跑自测:子进程(如 :push/:appbrand)直接跳过,
    // 避免每个进程都重复查联系人/发消息。进程名读不到时不拦截(照常跑)。
    String proc = currentProcessName();
    if (proc.startsWith("com.tencent.mm:")) {
        log("ApiSmokeTest: 非主进程(" + proc + "),跳过自测");
        return;
    }
    log("ApiSmokeTest: onLoad(身份项同步验,重测试推迟到后台线程)");

    log("ApiSmokeTest: loginWxid=" + getLoginWxid());
    log("ApiSmokeTest: loginAlias=" + getLoginAlias());

    Thread t = new Thread(makeDelayedRunner());
    t.setDaemon(true);
    t.setName("ApiSmokeTest-Delayed");
    t.start();
    log("ApiSmokeTest: 重测试已安排," + smokeDelayMs() + "ms 后在后台线程执行");
}

// 重测试(联系人查询/发图/download/发文本):全部在这里、只在插件的
// 后台延迟线程上执行,onLoad 同步段不许调用本方法里的任何接口。
void runSmokeTests() {
    log("ApiSmokeTest: 重测试开始(后台线程)");

    // 第二批用例要复用好友/群样本,列表先存到外层变量
    java.util.List smokeFriends = null;
    java.util.List smokeGroups = null;

    try {
        java.util.List friends = getFriendList();
        smokeFriends = friends;
        log("ApiSmokeTest: friendList size=" + (friends == null ? -1 : friends.size()));
        if (friends != null && friends.size() > 0) {
            FriendInfo f = (FriendInfo) friends.get(0);
            log("ApiSmokeTest: friend[0] wxid=" + f.getWxid() + " nick=" + f.getNickname() + " remark=" + f.getRemark() + " alias=" + f.getAlias());
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: getFriendList FAIL " + e);
    }

    try {
        java.util.List groups = getGroupList();
        smokeGroups = groups;
        log("ApiSmokeTest: groupList size=" + (groups == null ? -1 : groups.size()));
        if (groups != null && groups.size() > 0) {
            GroupInfo g = (GroupInfo) groups.get(0);
            log("ApiSmokeTest: group[0] roomId=" + g.getRoomId() + " name=" + g.getName() + " memberCount=" + g.getMemberCount());
            java.util.List members = getGroupMemberList(g.getRoomId());
            log("ApiSmokeTest: groupMemberList size=" + (members == null ? -1 : members.size()));
            if (members != null && members.size() > 0) {
                log("ApiSmokeTest: memberDisplayName=" + getDisplayName((String) members.get(0), g.getRoomId()));
            }
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: group FAIL " + e);
    }

    try {
        log("ApiSmokeTest: selfDisplayName=" + getDisplayName(getLoginWxid()));
    } catch (Throwable e) {
        log("ApiSmokeTest: getDisplayName FAIL " + e);
    }

    try {
        download("https://www.baidu.com/", cacheDir + "/smoke_download.html", null, file -> {
            log("ApiSmokeTest: download cb file=" + (file == null ? "null" : file.getAbsolutePath() + " len=" + file.length()));
        });
        log("ApiSmokeTest: download 已提交(异步,结果看 cb 行)");
    } catch (Throwable e) {
        log("ApiSmokeTest: download FAIL " + e);
    }

    try {
        byte[] png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==");
        java.io.File img = new java.io.File(cacheDir, "smoke_1x1.png");
        java.io.FileOutputStream fos = new java.io.FileOutputStream(img);
        fos.write(png);
        fos.close();
        boolean okImg = sendImage("filehelper", img.getAbsolutePath());
        log("ApiSmokeTest: sendImage(filehelper, 1x1.png) -> " + okImg);
    } catch (Throwable e) {
        log("ApiSmokeTest: sendImage FAIL " + e);
    }

    try {
        boolean okVideo = sendVideo("filehelper", cacheDir + "/smoke_no_such.mp4");
        log("ApiSmokeTest: sendVideo(nonexistent) -> " + okVideo + " (期望 false;真视频发送需真实 mp4 手测)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendVideo FAIL " + e);
    }

    // ---- 第二批:好友名家族(样本=好友首项) ----
    try {
        if (smokeFriends != null && smokeFriends.size() > 0) {
            FriendInfo f = (FriendInfo) smokeFriends.get(0);
            String w = f.getWxid();
            log("ApiSmokeTest: friendName=" + getFriendName(w));
            log("ApiSmokeTest: friendNickName=" + getFriendNickName(w));
            log("ApiSmokeTest: friendRemarkName=" + getFriendRemarkName(w));
            log("ApiSmokeTest: friendDisplayName=" + getFriendDisplayName(w));
        } else {
            log("ApiSmokeTest: nameFamily 跳过(好友列表为空)");
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: nameFamily FAIL " + e);
    }

    // ---- 第三批修正:头像改拿第一个真实好友测(排除 filehelper/gh_) ----
    // 第二批真机用好友首项测,首项恰是 filehelper,它在 img_flag 里
    // 本就可能无行,avatarUrl 测出空串无法判定对错。这里挑真实好友,
    // 并把 reserved1/reserved2 原始值一并打出来对照。
    try {
        String realWxid = null;
        if (smokeFriends != null) {
            for (int i = 0; i < smokeFriends.size(); i++) {
                FriendInfo f = (FriendInfo) smokeFriends.get(i);
                String w = f.getWxid();
                if (w == null) continue;
                if (w.equals("filehelper")) continue;
                if (w.startsWith("gh_")) continue;
                if (w.endsWith("@chatroom") || w.endsWith("@im.chatroom")) continue;
                realWxid = w;
                break;
            }
        }
        if (realWxid != null) {
            log("ApiSmokeTest: avatarFriend=" + realWxid);
            log("ApiSmokeTest: avatarUrl=" + getAvatarUrl(realWxid));
            log("ApiSmokeTest: avatarUrlBig=" + getAvatarUrl(realWxid, true));
            log("ApiSmokeTest: imgFlagRaw=" + getImgFlagRaw(realWxid));
        } else {
            log("ApiSmokeTest: avatar 跳过(好友列表里没有真实好友)");
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: avatar FAIL " + e);
    }

    // ---- 第二批:群成员数 + 群内名(样本=群首项/成员首项) ----
    try {
        if (smokeGroups != null && smokeGroups.size() > 0) {
            GroupInfo g = (GroupInfo) smokeGroups.get(0);
            log("ApiSmokeTest: groupMemberCount=" + getGroupMemberCount(g.getRoomId()));
            java.util.List members = getGroupMemberList(g.getRoomId());
            if (members != null && members.size() > 0) {
                String m0 = (String) members.get(0);
                log("ApiSmokeTest: friendDisplayNameInRoom=" + getFriendDisplayName(m0, g.getRoomId()));
                log("ApiSmokeTest: friendNameInRoom=" + getFriendName(m0, g.getRoomId()));
            }
        } else {
            log("ApiSmokeTest: groupCount 跳过(群列表为空)");
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: groupCount FAIL " + e);
    }

    // ---- 第二批:公众号列表 ----
    try {
        java.util.List officials = getOfficialList();
        log("ApiSmokeTest: officialList size=" + (officials == null ? -1 : officials.size()));
        if (officials != null && officials.size() > 0) {
            FriendInfo o = (FriendInfo) officials.get(0);
            log("ApiSmokeTest: official[0] wxid=" + o.getWxid() + " nick=" + o.getNickname());
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: getOfficialList FAIL " + e);
    }

    // ---- 第二批:标签列表(元素按 生态的 ContactLabelBean 反射读 id/name) ----
    try {
        java.util.List labels = getContactLabelList();
        log("ApiSmokeTest: labelList size=" + (labels == null ? -1 : labels.size()));
        if (labels != null && labels.size() > 0) {
            Object lb = labels.get(0);
            log("ApiSmokeTest: label[0] class=" + lb.getClass().getName());
            try {
                java.lang.reflect.Method gi = lb.getClass().getMethod("getLabelId");
                java.lang.reflect.Method gn = lb.getClass().getMethod("getLabelName");
                log("ApiSmokeTest: label[0] id=" + gi.invoke(lb, new Object[0]) + " name=" + gn.invoke(lb, new Object[0]));
            } catch (Throwable e2) {
                log("ApiSmokeTest: label[0] 读取失败 " + e2);
            }
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: getContactLabelList FAIL " + e);
    }

    // ---- 第二批:sendEmoji / sendVoice 只测参数校验(文件不存在应返回 false) ----
    try {
        boolean okEmoji = sendEmoji("filehelper", cacheDir + "/smoke_no_such_emoji.gif");
        log("ApiSmokeTest: sendEmoji(nonexistent) -> " + okEmoji + " (期望 false;真表情发送需真实表情文件手测)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendEmoji FAIL " + e);
    }

    try {
        boolean okVoice = sendVoice("filehelper", cacheDir + "/smoke_no_such.silk", 3);
        log("ApiSmokeTest: sendVoice(nonexistent) -> " + okVoice + " (期望 false;真语音发送需真实 silk/amr 文件手测)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendVoice FAIL " + e);
    }

    // ---- 第三批:发送类只测参数校验(不真发定位/名片/拍一拍) ----
    try {
        boolean locEmpty = sendLocation("", "测试地点", "测试描述", "113.0", "23.0", "16");
        log("ApiSmokeTest: sendLocation(emptyTalker) -> " + locEmpty + " (期望 false)");
        boolean locBad = sendLocation("filehelper", "测试地点", "测试描述", "abc", "23.0", "16");
        log("ApiSmokeTest: sendLocation(badCoord) -> " + locBad + " (期望 false)");
        boolean locJson = sendLocation("filehelper", new org.json.JSONObject());
        log("ApiSmokeTest: sendLocation(emptyJson) -> " + locJson + " (期望 false;空 JSON 无坐标)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendLocation FAIL " + e);
    }

    try {
        boolean cardEmpty = sendShareCard("", "wxid_a");
        log("ApiSmokeTest: sendShareCard(emptyTalker) -> " + cardEmpty + " (期望 false)");
        boolean cardNoTarget = sendShareCard("filehelper", "");
        log("ApiSmokeTest: sendShareCard(emptyWxid) -> " + cardNoTarget + " (期望 false)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendShareCard FAIL " + e);
    }

    try {
        boolean patEmpty = sendPat("", "wxid_a");
        log("ApiSmokeTest: sendPat(emptyTalker) -> " + patEmpty + " (期望 false)");
        boolean patNoTarget = sendPat("filehelper", "");
        log("ApiSmokeTest: sendPat(emptyTarget) -> " + patNoTarget + " (期望 false)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendPat FAIL " + e);
    }

    try {
        boolean mmNull = sendMediaMsg("filehelper", null, "wx123");
        log("ApiSmokeTest: sendMediaMsg(null) -> " + mmNull + " (期望 false)");
        boolean mmWrong = sendMediaMsg("filehelper", new Object(), "wx123");
        log("ApiSmokeTest: sendMediaMsg(wrongType) -> " + mmWrong + " (期望 false;非 WXMediaMessage)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendMediaMsg FAIL " + e);
    }

    try {
        boolean sfMissing = shareFile("filehelper", "测试文件", cacheDir + "/smoke_no_such.bin", "wx123");
        log("ApiSmokeTest: shareFile(nonexistent) -> " + sfMissing + " (期望 false)");
        boolean swEmpty = shareWebpage("", "标题", "描述", "https://example.com", null, "wx123");
        log("ApiSmokeTest: shareWebpage(emptyTalker) -> " + swEmpty + " (期望 false)");
    } catch (Throwable e) {
        log("ApiSmokeTest: share FAIL " + e);
    }

    // ---- 第三批:群/好友操作只用空 ID 调用(宿主应忽略,不真操作) ----
    try {
        verifyUser("", "ticket_xxx", 3);
        log("ApiSmokeTest: verifyUser(emptyWxid) 已调用(宿主应忽略并打日志)");
        addChatroomMember("", "wxid_x");
        addChatroomMember("", java.util.Arrays.asList("wxid_x"));
        inviteChatroomMember("", "wxid_x", "理由");
        delChatroomMember("", "wxid_x");
        modifyContactLabelList("", "重要");
        log("ApiSmokeTest: 群/标签空 ID 调用已提交(宿主应全部忽略)");
    } catch (Throwable e) {
        log("ApiSmokeTest: groupOps FAIL " + e);
    }

    // ---- 第三批:标签反查 + 历史消息(只打数量) ----
    try {
        java.util.List byId = getContactByLabelId("1");
        log("ApiSmokeTest: contactByLabelId size=" + (byId == null ? -1 : byId.size()));
        java.util.List byName = getContactByLabelName("重要");
        log("ApiSmokeTest: contactByLabelName size=" + (byName == null ? -1 : byName.size()));
    } catch (Throwable e) {
        log("ApiSmokeTest: labelQuery FAIL " + e);
    }

    try {
        java.util.List history = queryHistoryMsg("filehelper", 0L, true, 5);
        log("ApiSmokeTest: historyMsg size=" + (history == null ? -1 : history.size()));
    } catch (Throwable e) {
        log("ApiSmokeTest: queryHistoryMsg FAIL " + e);
    }

    // ---- 第三批:HTTP get/post(回调打一行) ----
    try {
        get("https://example.com", null, body -> {
            log("ApiSmokeTest: httpGet cb bodyLen=" + (body == null ? -1 : body.length()));
        });
        post("https://example.com", null, null, body -> {
            log("ApiSmokeTest: httpPost cb bodyLen=" + (body == null ? -1 : body.length()));
        });
        log("ApiSmokeTest: http get/post 已提交(异步,结果看 cb 行)");
    } catch (Throwable e) {
        log("ApiSmokeTest: http FAIL " + e);
    }

    // ---- 第三批:音频/步数/图片下载(校验与桩行为) ----
    try {
        long dur = getDuration(cacheDir + "/smoke_no_such.mp3");
        log("ApiSmokeTest: getDuration(nonexistent) -> " + dur + " (期望 0)");
        int c1 = mp3ToSilk(cacheDir + "/smoke_no_such.mp3", cacheDir + "/smoke_no_such.silk");
        log("ApiSmokeTest: mp3ToSilk -> " + c1 + " (期望 -1;宿主未集成 silk 编解码库)");
        int c2 = silkToMp3(cacheDir + "/smoke_no_such.silk", cacheDir + "/smoke_no_such.mp3");
        log("ApiSmokeTest: silkToMp3 -> " + c2 + " (期望 -1;同上)");
        uploadDeviceStep(0);
        log("ApiSmokeTest: uploadDeviceStep(0) 已调用(宿主应忽略非正步数)");
        downloadImg("md5", "cdnurl", "aeskey", cacheDir + "/smoke_img.jpg");
        downloadImg(null, cacheDir + "/smoke_img2.jpg");
        log("ApiSmokeTest: downloadImg 已调用(未实现桩,宿主侧应有明确日志)");
    } catch (Throwable e) {
        log("ApiSmokeTest: audioMisc FAIL " + e);
    }

    // ---- 第四批:朋友圈只测参数校验(绝不真发朋友圈) ----
    try {
        boolean snsEmpty = uploadText("");
        log("ApiSmokeTest: uploadText(empty) -> " + snsEmpty + " (期望 false)");
        boolean snsJson = uploadText(new org.json.JSONObject());
        log("ApiSmokeTest: uploadText(emptyJson) -> " + snsJson + " (期望 false)");
        boolean picStr = uploadTextAndPicList("自测", cacheDir + "/smoke_no_such_pic.jpg");
        log("ApiSmokeTest: uploadTextAndPicList(str nonexistent) -> " + picStr + " (期望 false)");
        boolean picList = uploadTextAndPicList("自测",
            java.util.Arrays.asList(cacheDir + "/smoke_no_such_pic.jpg"));
        log("ApiSmokeTest: uploadTextAndPicList(list nonexistent) -> " + picList + " (期望 false)");
        boolean picJson = uploadTextAndPicList(new org.json.JSONObject());
        log("ApiSmokeTest: uploadTextAndPicList(emptyJson) -> " + picJson + " (期望 false)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sns FAIL " + e);
    }

    // ---- 第四批:appmsg XML 变体只测参数校验(空 talker) ----
    try {
        boolean xmlEmpty = sendXmlMsg("", "<msg></msg>");
        log("ApiSmokeTest: sendXmlMsg(emptyTalker) -> " + xmlEmpty + " (期望 false)");
        boolean cipherEmpty = sendCipherMsg("", "标题", "内容");
        log("ApiSmokeTest: sendCipherMsg(emptyTalker) -> " + cipherEmpty + " (期望 false)");
        boolean noteEmpty = sendNoteMsg("", "接龙内容");
        log("ApiSmokeTest: sendNoteMsg(emptyTalker) -> " + noteEmpty + " (期望 false)");
        boolean brandEmpty = sendAppBrandMsg("", "标题", "pages/index", "gh_test");
        log("ApiSmokeTest: sendAppBrandMsg(emptyTalker) -> " + brandEmpty + " (期望 false)");
    } catch (Throwable e) {
        log("ApiSmokeTest: xmlMsg FAIL " + e);
    }

    // ---- 第四批:sendText 三参回调形态(只发 filehelper,无害) ----
    try {
        boolean cbSubmitted = sendText("filehelper", "ApiSmokeTest ping2", ok -> {
            log("ApiSmokeTest: sendText cb ok=" + ok + " (期望 true)");
        });
        log("ApiSmokeTest: sendText(带回调) -> " + cbSubmitted + " (期望 true)");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendTextCb FAIL " + e);
    }

    // ---- 第四批:快照桩 + NetScene 直送空参(只应打日志,不抛异常) ----
    // ---- 第五批:菜单 add* 在创建回调外直调,应被宿主忽略并打日志 ----
    try {
        compileSnapshot("extra/Main.java");
        evalSnapshot("extra/Main.java.bshs");
        addChatItemMenuItem("自测菜单", "info", msg -> {});
        addHomePopMenuItem("自测菜单", "info", () -> {});
        addConversationItemMenuItem("自测菜单", conv -> {});
        sendNetScene(null);
        addToQueue(null);
        log("ApiSmokeTest: 快照桩、菜单回调外直调与 sendNetScene(null) 已调用(宿主应打未实现/忽略日志)");
    } catch (Throwable e) {
        log("ApiSmokeTest: stubMisc FAIL " + e);
    }

    // ---- 第五批:输入框读写(读出原值再原样写回,无害往返) ----
    try {
        String inputBefore = getInputText();
        log("ApiSmokeTest: getInputText -> '" + inputBefore + "' (不在聊天页时为空串属正常)");
        boolean inputSet = setInputText(inputBefore);
        log("ApiSmokeTest: setInputText(原值写回) -> " + inputSet);
        log("ApiSmokeTest: getCurrentTalker -> " + getCurrentTalker());
    } catch (Throwable e) {
        log("ApiSmokeTest: inputText FAIL " + e);
    }

    // ---- 第六批:页面打开/弹窗只测空参校验(绝不真的打开页面、绝不弹窗);
    // 当前界面查询与会话状态读为只读项,可直接调用;状态写只测空参 ----
    try {
        log("ApiSmokeTest: openChat(empty) -> " + openChat("") + " (期望 false)");
        log("ApiSmokeTest: openContactInfo(empty) -> " + openContactInfo("") + " (期望 false)");
        log("ApiSmokeTest: openContactSettings(empty) -> " + openContactSettings("") + " (期望 false)");
        log("ApiSmokeTest: openUserMoments(empty) -> " + openUserMoments("") + " (期望 false)");
        log("ApiSmokeTest: openActivity(empty) -> " + openActivity("") + " (期望 false)");
        log("ApiSmokeTest: showDialog(empty) -> " + showDialog("", "", null, null) + " (期望 false)");
        log("ApiSmokeTest: showConfirmDialog(empty) -> " + showConfirmDialog("", "", null) + " (期望 false)");
        log("ApiSmokeTest: showInputDialog(empty) -> " + showInputDialog("", "", null) + " (期望 false)");
        log("ApiSmokeTest: setConversationTop(empty) -> " + setConversationTop("", true) + " (期望 false)");
        log("ApiSmokeTest: setConversationDnd(empty) -> " + setConversationDnd("", true) + " (期望 false)");
        log("ApiSmokeTest: markConversationRead(empty) -> " + markConversationRead("") + " (期望 false)");
        log("ApiSmokeTest: getCurrentActivity -> " + getCurrentActivity());
        log("ApiSmokeTest: getCurrentPage -> " + getCurrentPage());
        log("ApiSmokeTest: isInChat -> " + isInChat());
        log("ApiSmokeTest: isForeground -> " + isForeground());
        log("ApiSmokeTest: getUnreadCount(filehelper) -> " + getUnreadCount("filehelper"));
        log("ApiSmokeTest: getTotalUnreadCount -> " + getTotalUnreadCount());
        log("ApiSmokeTest: isConversationTop(filehelper) -> " + isConversationTop("filehelper"));
        log("ApiSmokeTest: isConversationDnd(filehelper) -> " + isConversationDnd("filehelper"));
        log("ApiSmokeTest: getChatInfo(filehelper) -> " + getChatInfo("filehelper"));
    } catch (Throwable e) {
        log("ApiSmokeTest: uiExt FAIL " + e);
    }

    // ---- 第七批:群信息页只测校验(空/非群 → false,绝不真打开);
    // 当前聊天信息只读直调;openSnsPost/键盘弹收会扰动界面,不调用 ----
    try {
        log("ApiSmokeTest: openChatroomInfo(empty) -> " + openChatroomInfo("") + " (期望 false)");
        log("ApiSmokeTest: openChatroomInfo(nonRoom) -> " + openChatroomInfo("filehelper") + " (期望 false)");
        log("ApiSmokeTest: getCurrentChatInfo -> " + getCurrentChatInfo() + " (不在聊天页时为 null 属正常)");
    } catch (Throwable e) {
        log("ApiSmokeTest: chatUi FAIL " + e);
    }

    // ---- 第八批:批发扩容 ----
    // 只读项直接真调打样本;打开类/写类/发送类只测空参校验,
    // 绝不真切 tab、不真开页、不真发输入框内容、不真开红包。
    try {
        log("ApiSmokeTest: getConversationList -> " + getConversationList());
        log("ApiSmokeTest: getTopConversations size -> " + getTopConversations().size());
        log("ApiSmokeTest: searchConversation(文件) size -> " + searchConversation("文件").size());
        log("ApiSmokeTest: searchConversation(empty) size -> " + searchConversation("").size());
        log("ApiSmokeTest: deleteConversation(empty) -> " + deleteConversation("") + " (期望 false)");
        log("ApiSmokeTest: getSelfInfo -> " + getSelfInfo());
        log("ApiSmokeTest: searchContact(文件) size -> " + searchContact("文件").size());
        log("ApiSmokeTest: searchContact(empty) size -> " + searchContact("").size());
        log("ApiSmokeTest: getFriendInfo(filehelper) -> " + getFriendInfo("filehelper"));
        log("ApiSmokeTest: getContactCount -> " + getContactCount());
        log("ApiSmokeTest: getBlackList size -> " + getBlackList().size());
        log("ApiSmokeTest: getNewFriendList size -> " + getNewFriendList().size());
        log("ApiSmokeTest: getMessageById(-1) -> " + getMessageById(-1L) + " (期望 null)");
        log("ApiSmokeTest: getMessageBySvrId(-1) -> " + getMessageBySvrId(-1L) + " (期望 null)");
        log("ApiSmokeTest: getRedPacketInfo(-1) -> " + getRedPacketInfo(-1L) + " (期望 null)");
        log("ApiSmokeTest: getChatTitle -> " + getChatTitle());
        log("ApiSmokeTest: getDeviceModel -> " + getDeviceModel());
        log("ApiSmokeTest: getAndroidVersion -> " + getAndroidVersion());
        log("ApiSmokeTest: getWeChatVersionName -> " + getWeChatVersionName());
        log("ApiSmokeTest: switchToTab(empty) -> " + switchToTab("") + " (期望 false)");
        log("ApiSmokeTest: openRedPacket(-1) -> " + openRedPacket(-1L) + " (期望 false)");
        log("ApiSmokeTest: openUrl(empty) -> " + openUrl("") + " (期望 false)");
        log("ApiSmokeTest: openUrl(weixin) -> " + openUrl("weixin://x") + " (期望 false)");
        log("ApiSmokeTest: showToast(empty) -> " + showToast("") + " (期望 false)");
        log("ApiSmokeTest: vibrate(0) -> " + vibrate(0L) + " (期望 false)");
        log("ApiSmokeTest: saveImageToGallery(empty) -> " + saveImageToGallery("") + " (期望 false)");
    } catch (Throwable e) {
        log("ApiSmokeTest: batch8 FAIL " + e);
    }

    // ---- 第九批:系统/设备 + 联系人全字段 + 群详情 + 朋友圈查询 + 插件文件 ----
    // 全部只读/校验:restartWeChat 绝不真调(会杀微信进程),
    // openAppDetailSettings 绝不真调(会真的跳系统设置页);
    // writePluginFile 只写自己目录内的 smoke_b9.txt(无害)。
    try {
        log("ApiSmokeTest: getBatteryLevel -> " + getBatteryLevel());
        log("ApiSmokeTest: isCharging -> " + isCharging());
        log("ApiSmokeTest: getNetworkType -> " + getNetworkType());
        log("ApiSmokeTest: isScreenOn -> " + isScreenOn());
        log("ApiSmokeTest: getContactInfo(filehelper) -> " + getContactInfo("filehelper"));
        log("ApiSmokeTest: getContactInfo(empty) -> " + getContactInfo("") + " (期望 null)");
        if (smokeGroups != null && smokeGroups.size() > 0) {
            GroupInfo g9 = (GroupInfo) smokeGroups.get(0);
            log("ApiSmokeTest: getChatroomInfo -> " + getChatroomInfo(g9.getRoomId()));
        } else {
            log("ApiSmokeTest: getChatroomInfo 跳过(群列表为空)");
        }
        log("ApiSmokeTest: getChatroomInfo(empty) -> " + getChatroomInfo("") + " (期望 null)");
        log("ApiSmokeTest: getSnsList size -> " + getSnsList(3).size() + " (SNS 连接未捕获时为 0 属正常,先打开一次朋友圈再看)");
        log("ApiSmokeTest: getSnsById(0) -> " + getSnsById(0L) + " (期望 null)");
        log("ApiSmokeTest: getPluginDir -> " + getPluginDir());
        boolean wOk = writePluginFile("smoke_b9.txt", "webox-b9");
        String rBack = readPluginFile("smoke_b9.txt");
        log("ApiSmokeTest: pluginFile write -> " + wOk + " read -> " + rBack + " (期望 true / webox-b9)");
        log("ApiSmokeTest: readPluginFile(../info.prop) -> '" + readPluginFile("../info.prop") + "' (期望空串:越界拒绝)");
    } catch (Throwable e) {
        log("ApiSmokeTest: batch9 FAIL " + e);
    }

    // ---- 第十批:开放 SQL + 只读扩展批发 + 系统/进程 + 工具箱 + 宿主协作 ----
    // 全部只读/纯计算/校验:逃生舱只测空参(绝不真开页),工具箱的
    // 真写文件项(zip/解压/压缩图/写文件)不调用;KV 往返用测试键
    // 且验完即删;广播发一条无副作用的 smoke_ping。
    try {
        java.util.List sqlRows = querySql("SELECT count(*) AS c FROM sqlite_master");
        log("ApiSmokeTest: querySql(sqlite_master) rows -> " + (sqlRows == null ? -1 : sqlRows.size())
            + " first -> " + (sqlRows == null || sqlRows.size() == 0 ? "空" : sqlRows.get(0)));
        log("ApiSmokeTest: querySql(DELETE) size -> " + querySql("DELETE FROM message").size() + " (期望 0:只读校验拒绝)");
        log("ApiSmokeTest: querySnsSql(sqlite_master) size -> " + querySnsSql("SELECT count(*) AS c FROM sqlite_master").size() + " (SNS 连接未捕获时为 0 属正常)");

        log("ApiSmokeTest: contactExists(filehelper) -> " + contactExists("filehelper"));
        log("ApiSmokeTest: getContactType(filehelper) -> " + getContactType("filehelper"));
        log("ApiSmokeTest: isFriend(filehelper) -> " + isFriend("filehelper"));
        log("ApiSmokeTest: isBlacklisted(filehelper) -> " + isBlacklisted("filehelper"));
        log("ApiSmokeTest: getGroupCount -> " + getGroupCount());
        log("ApiSmokeTest: getOfficialCount -> " + getOfficialCount());
        log("ApiSmokeTest: getFriendRequestCount -> " + getFriendRequestCount());
        log("ApiSmokeTest: getGroupsOfMember(self) size -> " + getGroupsOfMember(getLoginWxid()).size());
        log("ApiSmokeTest: getCommonGroups(self) size -> " + getCommonGroups(getLoginWxid()).size());
        log("ApiSmokeTest: searchGroups(测试) size -> " + searchGroups("测试").size());

        log("ApiSmokeTest: countMessages(filehelper) -> " + countMessages("filehelper"));
        log("ApiSmokeTest: countAllMessages -> " + countAllMessages());
        log("ApiSmokeTest: countMessagesByType(filehelper,1) -> " + countMessagesByType("filehelper", 1));
        log("ApiSmokeTest: countMessagesToday -> " + countMessagesToday());
        log("ApiSmokeTest: searchMessages(ApiSmokeTest,3) size -> " + searchMessages("ApiSmokeTest", 3).size());
        log("ApiSmokeTest: getLatestMessage(filehelper) -> " + (getLatestMessage("filehelper") != null));
        log("ApiSmokeTest: getImageMessages(filehelper,3) size -> " + getImageMessages("filehelper", 3).size());
        log("ApiSmokeTest: getMsgImgPath(-1) -> '" + getMsgImgPath(-1L) + "' (期望空串)");

        log("ApiSmokeTest: getSnsCount -> " + getSnsCount() + " (SNS 连接未捕获时异常值属正常)");
        log("ApiSmokeTest: getSnsCountByUser(self) -> " + getSnsCountByUser(getLoginWxid()));
        log("ApiSmokeTest: getSnsAuthorList(3) size -> " + getSnsAuthorList(3).size());
        log("ApiSmokeTest: getSnsSince(0,3) size -> " + getSnsSince(0L, 3).size());

        log("ApiSmokeTest: getMuteUnreadTotal -> " + getMuteUnreadTotal());
        log("ApiSmokeTest: getUnreadConversationCount -> " + getUnreadConversationCount());
        log("ApiSmokeTest: getTotalConversationCount -> " + getTotalConversationCount());
        log("ApiSmokeTest: getAtMeConversationList size -> " + getAtMeConversationList().size());
        log("ApiSmokeTest: getDndConversationList size -> " + getDndConversationList().size());
        log("ApiSmokeTest: getConversationLastTime(filehelper) -> " + getConversationLastTime("filehelper"));

        log("ApiSmokeTest: screen -> " + getScreenWidthPx() + "x" + getScreenHeightPx()
            + " density=" + getScreenDensity() + " dpi=" + getScreenDpi());
        log("ApiSmokeTest: getLocaleLanguage -> " + getLocaleLanguage());
        log("ApiSmokeTest: getTimeZoneId -> " + getTimeZoneId());
        log("ApiSmokeTest: isPackageInstalled(com.tencent.mm) -> " + isPackageInstalled("com.tencent.mm"));
        log("ApiSmokeTest: getWeChatVersionCode -> " + getWeChatVersionCode());
        log("ApiSmokeTest: memory total/avail -> " + getTotalMemoryBytes() + "/" + getAvailableMemoryBytes());
        log("ApiSmokeTest: storage total/free -> " + getStorageTotalBytes() + "/" + getStorageFreeBytes());
        log("ApiSmokeTest: getBatteryTemperature -> " + getBatteryTemperature());
        log("ApiSmokeTest: getBatteryVoltage -> " + getBatteryVoltage());
        log("ApiSmokeTest: getUptimeMillis -> " + getUptimeMillis());
        log("ApiSmokeTest: getProcessName -> " + getProcessName());
        log("ApiSmokeTest: isMainProcess -> " + isMainProcess());
        log("ApiSmokeTest: getMyPid -> " + getMyPid());
        log("ApiSmokeTest: getModuleVersion -> " + getModuleVersion());

        log("ApiSmokeTest: startActivity(empty) -> " + startActivity("") + " (期望 false)");
        log("ApiSmokeTest: sendIntent(empty) -> " + sendIntent("") + " (期望 false)");
        log("ApiSmokeTest: openScheme(empty) -> " + openScheme("") + " (期望 false)");
        log("ApiSmokeTest: openScheme(nocolon) -> " + openScheme("nocolon") + " (期望 false)");

        log("ApiSmokeTest: textMd5(webox) len -> " + textMd5("webox").length() + " (期望 32)");
        log("ApiSmokeTest: textSha256(webox) len -> " + textSha256("webox").length() + " (期望 64)");
        String b64 = base64Encode("WeBox第十批");
        log("ApiSmokeTest: base64 往返 -> " + "WeBox第十批".equals(base64Decode(b64)));
        String ue = urlEncode("a b&c");
        log("ApiSmokeTest: url 往返 -> " + "a b&c".equals(urlDecode(ue)));
        String b9Path = getPluginDir() + "/smoke_b9.txt";
        log("ApiSmokeTest: fileMd5(smoke_b9) len -> " + fileMd5(b9Path).length() + " (期望 32,文件为第九批所写)");
        log("ApiSmokeTest: base64EncodeFile(smoke_b9) -> " + base64EncodeFile(b9Path));
        log("ApiSmokeTest: readTextFile(smoke_b9) -> " + readTextFile(b9Path));
        log("ApiSmokeTest: fileExists(smoke_b9) -> " + fileExists(b9Path)
            + " size -> " + getFileSize(b9Path) + " mtime -> " + getFileLastModified(b9Path));
        log("ApiSmokeTest: listDir(pluginDir) size -> " + listDir(getPluginDir()).size());
        log("ApiSmokeTest: getImageSize(nonexistent) size -> " + getImageSize("/nonexistent/x.png").size() + " (期望 0)");
        java.util.Map pj = parseJson("{\"a\":1,\"b\":\"x\"}");
        log("ApiSmokeTest: parseJson -> " + pj + " toJson 往返 -> " + toJson(pj));
        log("ApiSmokeTest: formatTime(0) -> " + formatTime(0L));
        log("ApiSmokeTest: formatTime(now,yyyy) -> " + formatTime(getCurrentTimeMillis(), "yyyy"));
        log("ApiSmokeTest: randomUUID len -> " + randomUUID().length() + " (期望 36)");
        log("ApiSmokeTest: getCurrentTimeMillis -> " + getCurrentTimeMillis());
        log("ApiSmokeTest: getFileName -> " + getFileName("/a/b/c.txt")
            + " ext -> " + getFileExtension("/a/b/c.TXT"));

        setSharedValue("smoke_kv", "v10");
        Object kvBack = getSharedValue("smoke_kv");
        Object kvRemoved = removeSharedValue("smoke_kv");
        log("ApiSmokeTest: sharedKV 往返 -> " + kvBack + " / removed -> " + kvRemoved
            + " / after -> " + getSharedValue("smoke_kv") + " (期望 v10 / v10 / null)");
        broadcastToPlugins("smoke_ping", "hello");
        log("ApiSmokeTest: broadcastToPlugins(smoke_ping) 已发出(其他插件无此回调时无副作用)");
        log("ApiSmokeTest: callPluginMethod(self,smokeEcho) -> "
            + callPluginMethod("ApiSmokeTest", "smokeEcho", "hi") + " (期望 echo:hi)");
        log("ApiSmokeTest: callPluginMethod(missing) -> "
            + callPluginMethod("NoSuchPlugin", "smokeEcho", "hi") + " (期望 null)");
        log("ApiSmokeTest: isChatroom -> " + isChatroom("123@chatroom")
            + " isOfficialAccount -> " + isOfficialAccount("gh_xxxx")
            + " isSelfWxid(self) -> " + isSelfWxid(getLoginWxid()));
    } catch (Throwable e) {
        log("ApiSmokeTest: batch10 FAIL " + e);
    }

    // ---- 第十一批:朋友圈防删除归档 + 媒体解析(全部只读) ----
    // 只读归档计数 + 对最新一条活朋友圈试解媒体;绝不真删真发,
    // clearDeletedSns / setSnsArchiveEnabled 这类写侧只列名不调用。
    try {
        java.util.List deleted = getDeletedSnsList(5);
        log("ApiSmokeTest: getDeletedSnsList(5) -> " + (deleted == null ? -1 : deleted.size())
            + " isSnsArchiveEnabled -> " + isSnsArchiveEnabled());
        if (deleted != null && deleted.size() > 0) {
            Object firstDelId = ((java.util.Map) deleted.get(0)).get("snsId");
            log("ApiSmokeTest: getDeletedSnsById(first) -> "
                + (getDeletedSnsById(firstDelId) != null)
                + " getDeletedSnsComments(first) -> "
                + getDeletedSnsComments(firstDelId).size());
        }
        java.util.List latest = getSnsList(1);
        if (latest != null && latest.size() > 0) {
            Object sid = ((java.util.Map) latest.get(0)).get("snsId");
            java.util.List media = getSnsMediaList(sid);
            log("ApiSmokeTest: getSnsMediaList(latest) -> "
                + (media == null ? -1 : media.size()));
            Object detail = getSnsDetail(sid);
            log("ApiSmokeTest: getSnsDetail(latest) -> "
                + (detail == null ? "null"
                    : ("type=" + ((java.util.Map) detail).get("contentType")
                        + " mediaCount=" + ((java.util.Map) detail).get("mediaCount"))));
        } else {
            log("ApiSmokeTest: getSnsMediaList 跳过(无活朋友圈样本,SNS 连接可能未捕获)");
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: batch11 FAIL " + e);
    }

    // ---- 第十二批:朋友圈全量缓存(WA 式,只读计数) ----
    // 只读缓存总数与样本(数样本里的 deleted 标记);clearSnsCache
    // 写侧只列名不调用,不真清不真删。
    try {
        int cacheCount = getCachedSnsCount();
        java.util.List cached = getCachedSnsList(3);
        int delInSample = 0;
        if (cached != null) {
            for (int i = 0; i < cached.size(); i++) {
                Object d = ((java.util.Map) cached.get(i)).get("deleted");
                if (d != null && "true".equals(String.valueOf(d))) delInSample++;
            }
        }
        log("ApiSmokeTest: getCachedSnsCount -> " + cacheCount
            + " getCachedSnsList(3) -> " + (cached == null ? -1 : cached.size())
            + " deletedInSample=" + delInSample);
        if (cached != null && cached.size() > 0) {
            Object cid = ((java.util.Map) cached.get(0)).get("snsId");
            log("ApiSmokeTest: getCachedSnsById(first) -> "
                + (getCachedSnsById(cid) != null));
        }
    } catch (Throwable e) {
        log("ApiSmokeTest: batch12 FAIL " + e);
    }

    // ---- 第十三批:API 冲千(全部只读计数/取值,不真发不真删不真打开) ----
    // 写侧只列名不调用,留手动验:setViewText/setViewBackgroundHex/
    // animateViewAlpha/notifyWithId/vibratePattern/showLongToast/
    // fileAppendLine/fileWriteBase64/imageScaleToFile/setSharedMap。
    try {
        log("ApiSmokeTest: b13 apiCount=" + getApiCount()
            + " apiVersion=" + getApiVersion()
            + " pluginCount=" + getPluginCount()
            + " sharedCount=" + getSharedCount()
            + " chatType=" + getCurrentChatType());
        log("ApiSmokeTest: b13 msgStats allText=" + countAllTextMessages()
            + " allImage=" + countAllImageMessages()
            + " groupMsgs=" + countGroupMessages()
            + " sent=" + countSentMessages()
            + " todaySample=" + getAllMessagesToday(1).size()
            + " topTalker=" + getMostActiveTalker());
        java.util.List oneText = getAllTextMessages(1);
        if (oneText != null && oneText.size() > 0) {
            long mid = ((me.hd.wauxv.data.bean.MsgInfoBean) oneText.get(0)).getMsgId();
            log("ApiSmokeTest: b13 msgFields msgId=" + mid
                + " type=" + getMsgType(mid)
                + " talker=" + getMsgTalker(mid)
                + " isText=" + isMsgText(mid)
                + " mapKeys=" + getMessageMap(mid).size());
        }
        log("ApiSmokeTest: b13 contact labelCount=" + getLabelCount()
            + " verified=" + getVerifiedAccountCount()
            + " deleted=" + getDeletedContactCount()
            + " imRooms=" + getImChatroomCount()
            + " groupTotalMembers=" + getGroupTotalMembers());
        log("ApiSmokeTest: b13 sns myLiked=" + getMyLikedSnsCount()
            + " likesRecv=" + getSnsLikesReceivedCount()
            + " commentsRecv=" + getSnsCommentsReceivedCount()
            + " today=" + getSnsTodayCount()
            + " cacheDeleted=" + getCachedSnsDeletedCount());
        log("ApiSmokeTest: b13 conv group=" + countGroupConversations()
            + " private=" + countPrivateConversations()
            + " official=" + countOfficialConversations()
            + " totalMsgCount=" + getTotalConversationMsgCount());
        log("ApiSmokeTest: b13 device brand=" + getBuildBrand()
            + " release=" + getAndroidRelease()
            + " sdk=" + getAndroidSdkInt()
            + " net=" + getActiveNetworkTypeName()
            + " apps=" + getInstalledAppCount()
            + " wxInstall=" + getWeChatInstallTime());
        log("ApiSmokeTest: b13 self nick=" + getSelfNickname()
            + " gender=" + getSelfGenderText()
            + " talkerType(filehelper)=" + getTalkerType("filehelper")
            + " mainThread=" + isMainThread());
        log("ApiSmokeTest: b13 tools rev=" + strReverse("abc")
            + " clamp=" + numClampInt(15, 0, 10)
            + " fmtBytes=" + numFormatBytes(1536)
            + " weekday=" + dateWeekdayTextCn(dateNowSeconds())
            + " jsonPath=" + jsonGetPath("{\"a\":{\"b\":7}}", "a.b")
            + " sha512len=" + textSha512("webox").length());
        log("ApiSmokeTest: b13 ui screenDp=" + getScreenWidthDp(getTopActivity()) + "x" + getScreenHeightDp(getTopActivity())
            + " statusBarPx=" + getStatusBarHeightPx(getTopActivity())
            + " keyboard=" + isKeyboardVisible(getTopActivity())
            + " focusClass=" + getFocusedViewClassName(getTopActivity()));
    } catch (Throwable e) {
        log("ApiSmokeTest: batch13 FAIL " + e);
    }

    // ---- 第十四批 B14-BLOCK-START ----
    // 第十四批:字段矩阵/查询组合/UI 构建/生态基建(全部只读或纯构造,
    // 不真发不真删不弹窗)。写侧只列名不调用,留手动验:
    // showListDialog/showSingleChoiceDialog/showMultiChoiceDialog/
    // showSeekBarDialog/showProgressDialog/showDatePickerDialog/
    // showTimePickerDialog/showCustomViewDialog/showBottomListDialog/
    // showPopupMenu/showListPopup/postDelayedTask/postIntervalTask/
    // registerService/callService/watchPluginDir/setSpinnerItems/
    // loadWebViewUrl/httpPostJson/setViewPivot/appendStyledText。
    try {
        log("ApiSmokeTest: b14 apiCount=" + getApiCount()
            + " hostLogs=" + getRecentHostLogs(3).size() + "/" + getHostLogCount()
            + " clipHist=" + getClipboardHistory(3).size()
            + " cfgKeys=" + getConfigKeys().size()
            + " files=" + listPluginFiles().size()
            + " dirBytes=" + getPluginDirSizeBytes()
            + " tasks=" + getActiveTaskCount()
            + " hasSvc=" + hasService("none", "x"));
        log("ApiSmokeTest: b14 msgCombo typeSince=" + countMessagesByTypeSince("filehelper", 1, 0)
            + " allTypeSince=" + countAllMessagesByTypeSince(1, 0)
            + " sentType=" + countSentMessagesByType(1)
            + " recvSince=" + countReceivedMessagesSince(0)
            + " atMe=" + countAtMeMessages("filehelper")
            + " kwIds=" + getKeywordMessageIds("filehelper", "ApiSmokeTest", 5).size()
            + " thisYear=" + countMessagesThisYear()
            + " types=" + getDistinctMsgTypes("filehelper").size()
            + " weekday=" + getBusiestWeekday("filehelper"));
        java.util.List b14Text = getAllTextMessages(1);
        if (b14Text != null && b14Text.size() > 0) {
            long b14mid = ((me.hd.wauxv.data.bean.MsgInfoBean) b14Text.get(0)).getMsgId();
            log("ApiSmokeTest: b14 msgFields msgId=" + b14mid
                + " quoteSvr=" + getMsgQuoteSvrId(b14mid)
                + " patSvr=" + getMsgPatSvrId(b14mid)
                + " sysType=" + getMsgSysType(b14mid)
                + " emojiMd5=" + getMsgEmojiMd5(b14mid)
                + " talkerId=" + getMsgTalkerId(b14mid)
                + " seq=" + getMsgSeq(b14mid)
                + " transfer=" + (getMsgTransferMap(b14mid) != null)
                + " rpWish=" + getMsgRedPacketWish(b14mid));
        }
        log("ApiSmokeTest: b14 snsCombo myComments=" + countMySnsComments()
            + " topLikers=" + getTopLikersOfMe(3).size()
            + " ranking=" + getSnsAuthorRanking(3).size()
            + " typeCount=" + countSnsByContentType(1)
            + " cachedBetween=" + getCachedSnsBetween(0, 4102444800L, 3).size()
            + " commentText=" + getSnsCommentTextById(1).length());
        log("ApiSmokeTest: b14 contact rooms=" + getChatroomsSortedByMemberCount(3).size()
            + " byType=" + countContactsByType(1)
            + " convUnread=" + getConversationUnreadCount("filehelper")
            + " unreadGroups=" + countUnreadGroupConversations()
            + " groupUnreadTotal=" + getTotalGroupUnread()
            + " unreadTalkers=" + getUnreadTalkers(3).size()
            + " kindPrivate=" + getConversationListByKind("private", 3).size());
        log("ApiSmokeTest: b14 summary self=" + (getSelfSummary() != null)
            + " talker=" + (getTalkerSummary("filehelper") != null)
            + " ui title=" + (createTitleBarView("t") != null)
            + " badge=" + (createBadgeView("3") != null)
            + " gravityCenter=" + getGravityValue("center")
            + " textView=" + (createTextView("hi") != null));
    } catch (Throwable e) {
        log("ApiSmokeTest: batch14 FAIL " + e);
    }
    // ---- 第十四批 B14-BLOCK-END ----

    try {
        sendText("filehelper", "ApiSmokeTest ping");
        log("ApiSmokeTest: ping 已提交(异步发送),引用+撤回自测在 onHandleMsg 里进行");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendText FAIL " + e);
    }
}

// ---- 第十四批:新回调(只计数 + 前 3 次打日志,不做任何动作) ----

int b14CbCount = 0;

void b14CbLog(String name, String detail) {
    b14CbCount++;
    if (b14CbCount <= 3) {
        log("ApiSmokeTest: b14cb " + name + " " + detail);
    }
}

void onSnsNewPost(long snsId, Object snapshot) {
    b14CbLog("onSnsNewPost", "snsId=" + snsId);
}

void onChatEnter(String talker) {
    b14CbLog("onChatEnter", "talker=" + talker);
}

void onChatExit(String talker) {
    b14CbLog("onChatExit", "talker=" + talker);
}

void onInputTextChange(String text) {
    b14CbLog("onInputTextChange", "len=" + (text == null ? -1 : text.length()));
}

void onConfigChange(String key) {
    b14CbLog("onConfigChange", "key=" + key);
}

void onPageShow() {
    b14CbLog("onPageShow", "");
}

void onPageHide() {
    b14CbLog("onPageHide", "");
}

// ---- 第七批:聊天条目绑定回调(宿主在每条消息 item 绑定时分发) ----
// 只统计触发次数、打前 3 次日志,绝不修改 view(宿主契约:此回调
// 只许轻量 view 操作;条目装饰的真机效果由 ChatTimeTag 插件验证)。

int bindChatItemCount = 0;

void onBindChatItem(Object view, Object msgInfoBean) {
    bindChatItemCount++;
    if (bindChatItemCount <= 3) {
        log("ApiSmokeTest: onBindChatItem 触发 #" + bindChatItemCount
            + " talker=" + msgInfoBean.getTalker() + " msgId=" + msgInfoBean.getMsgId());
    }
}

// ---- 第九批 G:会话列表条目绑定 + 个人页回调(宿主分发) ----
// 与 onBindChatItem 同契约:只统计触发次数、打前 3 次日志,
// 绝不修改 view。

int bindConversationItemCount = 0;

void onBindConversationItem(Object view, Object conversationBean) {
    bindConversationItemCount++;
    if (bindConversationItemCount <= 3) {
        log("ApiSmokeTest: onBindConversationItem 触发 #" + bindConversationItemCount
            + " username=" + conversationBean.getUsername()
            + " unread=" + conversationBean.getUnReadCount());
    }
}

int profilePageCount = 0;

void onProfilePage(Object view) {
    profilePageCount++;
    if (profilePageCount <= 3) {
        log("ApiSmokeTest: onProfilePage 触发 #" + profilePageCount
            + " view=" + (view == null ? "null" : view.getClass().getName()));
    }
}

// ---- 第五批:三个菜单创建回调(宿主在菜单构建时分发) ----
// 回调里只登记一个测试菜单项,点击回调只打日志,不做任何业务动作;
// 真机需手动长按消息 / 点主页 + / 长按会话验证菜单项出现与点击日志。

void onCreateChatItemMenu(Object msgInfoBean) {
    log("ApiSmokeTest: onCreateChatItemMenu 触发 talker=" + msgInfoBean.getTalker());
    addChatItemMenuItem("冒烟测试项", "info", msg -> {
        log("ApiSmokeTest: 聊天菜单项被点击 msgId=" + msg.getMsgId());
    });
}

void onCreateHomePopMenu() {
    log("ApiSmokeTest: onCreateHomePopMenu 触发");
    addHomePopMenuItem("冒烟测试项", "info", () -> {
        log("ApiSmokeTest: 主页菜单项被点击");
    });
}

void onCreateConversationItemMenu(Object conversationBean) {
    log("ApiSmokeTest: onCreateConversationItemMenu 触发 username=" + conversationBean.getUsername());
    addConversationItemMenuItem("冒烟测试项", conv -> {
        log("ApiSmokeTest: 会话菜单项被点击 username=" + conv.getUsername());
    });
}

// ---- 第十批:系统事件 + 插件间广播回调(宿主分发) ----
// 与其他事件回调同契约:只统计触发次数、打前 3 次日志,不做业务。

/** callPluginMethod 自调用样本:第十批小节里调自己验返回值。 */
String smokeEcho(Object x) {
    return "echo:" + x;
}

int pluginBroadcastCount = 0;

void onPluginBroadcast(Object fromId, Object action, Object data) {
    pluginBroadcastCount++;
    if (pluginBroadcastCount <= 3) {
        log("ApiSmokeTest: onPluginBroadcast 触发 #" + pluginBroadcastCount
            + " from=" + fromId + " action=" + action + " data=" + data);
    }
}

int clipboardChangeCount = 0;

void onClipboardChange(Object text) {
    clipboardChangeCount++;
    if (clipboardChangeCount <= 3) {
        log("ApiSmokeTest: onClipboardChange 触发 #" + clipboardChangeCount
            + " text=" + text);
    }
}

int screenOnCount = 0;

void onScreenOn() {
    screenOnCount++;
    if (screenOnCount <= 3) {
        log("ApiSmokeTest: onScreenOn 触发 #" + screenOnCount);
    }
}

int screenOffCount = 0;

void onScreenOff() {
    screenOffCount++;
    if (screenOffCount <= 3) {
        log("ApiSmokeTest: onScreenOff 触发 #" + screenOffCount);
    }
}

int networkChangeCount = 0;

void onNetworkChange(Object type) {
    networkChangeCount++;
    if (networkChangeCount <= 3) {
        log("ApiSmokeTest: onNetworkChange 触发 #" + networkChangeCount
            + " type=" + type);
    }
}

int batteryChangeCount = 0;

void onBatteryChange(Object level, Object charging) {
    batteryChangeCount++;
    if (batteryChangeCount <= 3) {
        log("ApiSmokeTest: onBatteryChange 触发 #" + batteryChangeCount
            + " level=" + level + " charging=" + charging);
    }
}

// ---- 第十一批:朋友圈删除回调(宿主分发) ----
// 只统计触发次数、打前 3 次日志;真机手测:让好友发圈再删(或删
// 评论),日志里应有触发行,且 getDeletedSnsList 计数随之增长。

int snsDeleteCount = 0;

void onSnsDelete(Object snsId, Object snapshot) {
    snsDeleteCount++;
    if (snsDeleteCount <= 3) {
        log("ApiSmokeTest: onSnsDelete 触发 #" + snsDeleteCount
            + " snsId=" + snsId
            + " user=" + (snapshot == null ? "null"
                : ((java.util.Map) snapshot).get("userName")));
    }
}

int snsCommentDeleteCount = 0;

void onSnsCommentDelete(Object snsId, Object snapshot) {
    snsCommentDeleteCount++;
    if (snsCommentDeleteCount <= 3) {
        log("ApiSmokeTest: onSnsCommentDelete 触发 #" + snsCommentDeleteCount
            + " snsId=" + snsId
            + " text=" + (snapshot == null ? "null"
                : ((java.util.Map) snapshot).get("contentText")));
    }
}

void onHandleMsg(Object msgInfoBean) {
    try {
        if (quoteRevokeTried) return;
        if (!"filehelper".equals(msgInfoBean.getTalker())) return;
        if (!msgInfoBean.isSend()) return;
        if (!"ApiSmokeTest ping".equals(msgInfoBean.getContent())) return;
        quoteRevokeTried = true;
        long mid = msgInfoBean.getMsgId();
        log("ApiSmokeTest: 捕获 ping msgId=" + mid + ",开始引用+撤回自测");
        boolean q = sendQuoteMsg("filehelper", "ApiSmokeTest quote", mid);
        log("ApiSmokeTest: sendQuoteMsg -> " + q);
        boolean r = revokeMsg(mid);
        log("ApiSmokeTest: revokeMsg(ping) -> " + r);
    } catch (Throwable e) {
        log("ApiSmokeTest: quote/revoke FAIL " + e);
    }
}
