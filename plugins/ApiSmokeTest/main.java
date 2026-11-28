// ============================================================
// API 扩容第一批冒烟自测插件(验证用,不提供实际功能)
//
// 目的:逐个调用 API 扩容第一批的新接口并把结果打进宿主日志,
// 装机后看 LSPosed 日志([WAHost] 前缀,搜 ApiSmokeTest)即可验全套:
//   身份:getLoginWxid / getLoginAlias(不再是空串桩)
//   联系人:getFriendList / getGroupList / getGroupMemberList /
//          getDisplayName(单参+群内双参),且 FriendInfo/GroupInfo
//          按 WA 的类名 import 后强转可用
//   网络:download(异步回调,下百度首页到 cacheDir)
//   发送:sendImage 给 filehelper 发一张本地生成的 1x1 PNG;
//        sendVideo 只测参数校验(文件不存在应返回 false,真视频
//        发送请放一个真实 mp4 到 cacheDir 后手动调用验证);
//        sendQuoteMsg / revokeMsg 在 onHandleMsg 里拿自己刚发的
//        ping 文本的 msgId 做引用+撤回(只动 filehelper,无害)
// 任一项 FAIL 或 size=-1 即该接口在真机没通,结合宿主侧
// WeChatContacts / WeChatMediaSender 的日志行定位。
// 只在微信主进程跑(子进程 onLoad 打一行「跳过自测」即返回);
// 宿主的 eval+onLoad 在专用后台加载线程上执行,不会堵微信主线程。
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

void onLoad() {
    // 只在微信主进程真正跑自测:子进程(如 :push/:appbrand)直接跳过,
    // 避免每个进程都重复查联系人/发消息。进程名读不到时不拦截(照常跑)。
    String proc = currentProcessName();
    if (proc.startsWith("com.tencent.mm:")) {
        log("ApiSmokeTest: 非主进程(" + proc + "),跳过自测");
        return;
    }
    log("ApiSmokeTest: onLoad");

    log("ApiSmokeTest: loginWxid=" + getLoginWxid());
    log("ApiSmokeTest: loginAlias=" + getLoginAlias());

    try {
        java.util.List friends = getFriendList();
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

    try {
        sendText("filehelper", "ApiSmokeTest ping");
        log("ApiSmokeTest: ping 已发送,引用+撤回自测在 onHandleMsg 里进行");
    } catch (Throwable e) {
        log("ApiSmokeTest: sendText FAIL " + e);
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
