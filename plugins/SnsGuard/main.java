// ============================================================
// 朋友圈守护(WeBox 内置插件,第十一批防删除,第十二批改版):
// WA 式朋友圈增强——全量缓存 + 防删除
//
// 缓存与删除感知在宿主侧(WeChatSnsGuard):宿主 hook WCDB 的
// insert/replace/update/delete/execSQL,把流经本地的朋友圈
// (SnsInfo/SnsComment)全部缓存进宿主私有文件
// (files/WeBox/sns_cache.json);有人删圈/删评论时,宿主在删除
// 瞬间抓整行给缓存条目打「已删除」标记,再经回调 onSnsDelete
// / onSnsCommentDelete 通知插件。本插件只做展示与提醒:
// - 收到删除回调:打日志 + toast(带作者名,提示缓存里还在);
// - 整页(onCreatePage):「朋友圈缓存」时间线,全部缓存帖新→旧
//   排列,删掉的带红色「已删除」标记,点条目看详情(正文全文
//   + 媒体地址 + 已删除评论),详情里可一键下载媒体到插件
//   目录、可把图文一条转发回朋友圈(视频类只转文案);
// - 小面板(openSettings):缓存开关(宿主开关)、提醒开关
//   (本插件 config)、打开缓存页、清空已删除、清空缓存。
//
// 红线:不自动点赞、不自动评论(不做自动化社交互动)。
// 语法按原版 BeanShell 写(无 lambda);点击一律走宿主
// setClick(view, "方法名"),回调签名带 View 参数(无参版宿主
// 按签名找不到方法,会静默失效——2026-11-29 真机踩过)。
// ============================================================

import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

boolean toastOn = true;
settingsDlg = null;
detailDlg = null;
archiveBtnField = null;
toastBtnField = null;
pageListField = null;
countsField = null;

// 转发状态(下载回调齐了才发布)
String repostTextField = "";
int repostTotalField = 0;
int repostDoneField = 0;
repostPathsField = null;

void onLoad() {
    toastOn = getBoolean("toastOn", true);
    log("SnsGuard: 朋友圈守护已启用(朋友圈缓存=" + isSnsArchiveEnabled()
        + ", 删除提醒=" + toastOn + ")");
}

// ---------- 小工具 ----------

String strOf(Object o) {
    return o == null ? "" : String.valueOf(o);
}

long longOf(Object o) {
    try {
        return ((Number) o).longValue();
    } catch (Throwable e) {
        return 0L;
    }
}

int intOf(Object o) {
    try {
        return ((Number) o).intValue();
    } catch (Throwable e) {
        return 0;
    }
}

String authorOf(Object userName) {
    String u = strOf(userName);
    if (u.length() == 0) return "未知作者";
    try {
        String n = getDisplayName(u);
        if (n != null && n.length() > 0) return n;
    } catch (Throwable e) {}
    return u;
}

String fmtTime(long sec) {
    if (sec <= 0) return "";
    return new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        .format(new Date(sec * 1000L));
}

String abbrev(String s, int max) {
    if (s == null) return "";
    String t = s.replace('\n', ' ');
    if (t.length() <= max) return t;
    return t.substring(0, max) + "…";
}

String extOf(String url) {
    String u = url;
    int q = u.indexOf('?');
    if (q > 0) u = u.substring(0, q);
    int dot = u.lastIndexOf('.');
    if (dot > 0 && u.length() - dot <= 5) return u.substring(dot);
    return ".jpg";
}

android.graphics.drawable.Drawable roundRect(int color, float radius) {
    android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(radius);
    d.setStroke(2, Color.argb(110, 255, 255, 255));
    return d;
}

android.widget.Button styleBtn(android.app.Activity ctx, String text) {
    android.widget.Button b = new android.widget.Button(ctx);
    b.setText(text);
    b.setAllCaps(false);
    b.setTextSize(15);
    b.setPadding(24, 30, 24, 30);
    b.setTextColor(Color.argb(255, 236, 236, 236));
    b.setBackground(roundRect(Color.argb(56, 255, 255, 255), 48f));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.setMargins(0, 10, 0, 10);
    b.setLayoutParams(lp);
    return b;
}

// ---------- 删除回调(宿主分发) ----------

void onSnsDelete(snsId, info) {
    try {
        String author = "";
        String text = "";
        if (info != null) {
            author = authorOf(((Map) info).get("userName"));
        }
        try {
            Map detail = getSnsDetail(longOf(snsId));
            if (detail != null) text = strOf(detail.get("text"));
        } catch (Throwable e) {}
        log("SnsGuard: 朋友圈被删除 作者=" + author + " snsId=" + snsId
            + " 正文=" + abbrev(text, 40));
        if (toastOn) toast("「" + author + "」删除了一条朋友圈(缓存里还在)");
    } catch (Throwable t) {
        log("SnsGuard: onSnsDelete 异常: " + t);
    }
}

void onSnsCommentDelete(snsId, info) {
    try {
        String author = "";
        String content = "";
        if (info != null) {
            author = authorOf(((Map) info).get("userName"));
            content = strOf(((Map) info).get("contentText"));
        }
        log("SnsGuard: 评论被删除 snsId=" + snsId + " 作者=" + author
            + " 内容=" + abbrev(content, 40));
        if (toastOn && content.length() > 0) {
            toast("「" + author + "」的一条朋友圈评论被删除(缓存里还在)");
        }
    } catch (Throwable t) {
        log("SnsGuard: onSnsCommentDelete 异常: " + t);
    }
}

// ---------- 整页:朋友圈缓存时间线(WA 式全量缓存) ----------

android.view.View onCreatePage() {
    try {
        android.app.Activity ctx = getTopActivity();
        if (ctx == null) return null;
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(40, 32, 40, 32);

        TextView title = new TextView(ctx);
        title.setText("朋友圈缓存");
        title.setTextSize(18);
        title.setTextColor(Color.argb(255, 255, 255, 255));
        root.addView(title);

        countsField = new TextView(ctx);
        countsField.setText("缓存 … 条");
        countsField.setTextSize(13);
        countsField.setTextColor(Color.argb(200, 255, 214, 150));
        countsField.setPadding(0, 8, 0, 0);
        root.addView(countsField);

        TextView hint = new TextView(ctx);
        hint.setText("流经本地的朋友圈都在这里 · 删掉的会标红「已删除」,缓存里照样看 · 点条目看详情");
        hint.setTextSize(12);
        hint.setTextColor(Color.argb(160, 255, 255, 255));
        hint.setPadding(0, 8, 0, 8);
        root.addView(hint);

        android.widget.Button refreshBtn = styleBtn(ctx, "刷新");
        setClick(refreshBtn, "onRefreshPageClick");
        root.addView(refreshBtn);

        pageListField = new LinearLayout(ctx);
        pageListField.setOrientation(LinearLayout.VERTICAL);
        root.addView(pageListField);
        fillPageList(ctx);
        return root;
    } catch (Throwable t) {
        log("SnsGuard: 整页界面异常: " + t);
        return null;
    }
}

void onRefreshPageClick(View v) {
    try {
        fillPageList((android.app.Activity) v.getContext());
    } catch (Throwable t) {
        log("SnsGuard: 刷新列表异常: " + t);
    }
}

boolean boolOf(Object o) {
    if (o == null) return false;
    if (o instanceof Boolean) return ((Boolean) o).booleanValue();
    return "true".equals(String.valueOf(o));
}

void fillPageList(android.app.Activity ctx) {
    if (pageListField == null) return;
    pageListField.removeAllViews();
    // 顶部计数:总数走宿主计数,已删除数走已删除列表长度(上限内精确)
    try {
        int total = getCachedSnsCount();
        List del = null;
        try { del = getDeletedSnsList(2000); } catch (Throwable e) {}
        int delCount = del != null ? del.size() : 0;
        if (countsField != null) {
            countsField.setText("缓存 " + total + " 条 · 其中已删除 " + delCount + " 条");
        }
    } catch (Throwable e) {
        log("SnsGuard: 读缓存计数异常: " + e);
    }
    List list = null;
    try {
        list = getCachedSnsList(100);
    } catch (Throwable e) {
        log("SnsGuard: 读缓存列表异常: " + e);
    }
    if (list == null || list.size() == 0) {
        TextView empty = new TextView(ctx);
        empty.setText("缓存还是空的。打开朋友圈刷一会儿,流经本地的帖子会自动缓存到这里。");
        empty.setTextSize(14);
        empty.setTextColor(Color.argb(200, 220, 220, 220));
        empty.setPadding(4, 24, 4, 24);
        pageListField.addView(empty);
        return;
    }
    for (int i = 0; i < list.size(); i++) {
        Map item = (Map) list.get(i);
        long snsId = longOf(item.get("snsId"));
        boolean deleted = boolOf(item.get("deleted"));
        String author = authorOf(item.get("userName"));
        long ctime = longOf(item.get("createTime"));
        String text = strOf(item.get("text"));
        int mediaCount = intOf(item.get("mediaCount"));
        String label = author + "  " + fmtTime(ctime)
            + (deleted ? "  [已删除]" : "")
            + "\n" + abbrev(text, 60)
            + "\n媒体 " + mediaCount + " 个 · 点按查看详情";
        TextView row = new TextView(ctx);
        // 已删除标记标红(Spannable 失败就退回纯文本,不影响整行显示)
        try {
            android.text.SpannableString ss = new android.text.SpannableString(label);
            int markAt = label.indexOf("[已删除]");
            if (markAt >= 0) {
                ss.setSpan(
                    new android.text.style.ForegroundColorSpan(Color.argb(255, 255, 92, 92)),
                    markAt, markAt + "[已删除]".length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            row.setText(ss);
        } catch (Throwable e) {
            row.setText(label);
        }
        row.setTextSize(14);
        row.setTextColor(Color.argb(255, 236, 236, 236));
        row.setPadding(28, 24, 28, 24);
        row.setBackground(roundRect(Color.argb(40, 255, 255, 255), 36f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 12, 0, 12);
        row.setLayoutParams(lp);
        row.setTag(Long.valueOf(snsId));
        setClick(row, "onCacheItemClick");
        pageListField.addView(row);
    }
}

// ---------- 详情 ----------

void onCacheItemClick(View v) {
    try {
        Object tag = v.getTag();
        if (tag == null) return;
        showDetail(((Number) tag).longValue());
    } catch (Throwable t) {
        log("SnsGuard: 打开详情异常: " + t);
    }
}

void showDetail(long snsId) {
    try {
        android.app.Activity ctx = getTopActivity();
        if (ctx == null) {
            toast("当前没有可用界面");
            return;
        }
        Map detail = null;
        Map item = null;
        try { detail = getSnsDetail(snsId); } catch (Throwable e) {}
        try { item = getCachedSnsById(snsId); } catch (Throwable e) {}
        if (item == null) {
            try { item = getDeletedSnsById(snsId); } catch (Throwable e) {}
        }
        if (detail == null && item == null) {
            toast("这条缓存已不存在");
            return;
        }
        boolean deleted = false;
        if (detail != null) deleted = boolOf(detail.get("deleted"));
        if (!deleted && item != null) deleted = boolOf(item.get("deleted"));
        String author = authorOf(item != null ? item.get("userName")
            : (detail != null ? detail.get("userName") : ""));
        long ctime = item != null ? longOf(item.get("createTime"))
            : (detail != null ? longOf(detail.get("createTime")) : 0L);
        String text = detail != null ? strOf(detail.get("text")) : "";
        List media = detail != null ? (List) detail.get("media") : null;
        List comments = null;
        try { comments = getDeletedSnsComments(snsId); } catch (Throwable e) {}

        LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(52, 44, 52, 30);
        layout.setBackground(roundRect(Color.argb(230, 36, 36, 42), 64f));

        TextView title = new TextView(ctx);
        title.setText(author + " 的朋友圈");
        title.setTextSize(17);
        title.setTextColor(Color.argb(255, 255, 255, 255));
        layout.addView(title);

        TextView time = new TextView(ctx);
        time.setText(fmtTime(ctime) + (deleted
            ? " 发布 · 已被作者删除(缓存里还在)"
            : " 发布 · 缓存副本"));
        time.setTextSize(12);
        time.setTextColor(Color.argb(160, 255, 255, 255));
        time.setPadding(0, 6, 0, 14);
        layout.addView(time);

        TextView body = new TextView(ctx);
        body.setText(text.length() > 0 ? text : "(无正文)");
        body.setTextSize(15);
        body.setTextColor(Color.argb(255, 236, 236, 236));
        body.setPadding(0, 0, 0, 14);
        layout.addView(body);

        if (media != null && media.size() > 0) {
            for (int i = 0; i < media.size(); i++) {
                Map m = (Map) media.get(i);
                String url = strOf(m.get("url"));
                String live = strOf(m.get("liveVideoUrl"));
                TextView mv = new TextView(ctx);
                mv.setText("媒体" + (i + 1) + ": " + (url.length() > 0 ? url : "(无地址)")
                    + (live.length() > 0 ? "\n实况视频: " + live : ""));
                mv.setTextSize(12);
                mv.setTextColor(Color.argb(200, 190, 220, 255));
                mv.setPadding(0, 4, 0, 4);
                layout.addView(mv);
            }
        }

        if (comments != null && comments.size() > 0) {
            TextView ch = new TextView(ctx);
            ch.setText("已删除评论 " + comments.size() + " 条:");
            ch.setTextSize(13);
            ch.setTextColor(Color.argb(255, 255, 214, 150));
            ch.setPadding(0, 12, 0, 4);
            layout.addView(ch);
            for (int i = 0; i < comments.size(); i++) {
                Map cm = (Map) comments.get(i);
                TextView cv = new TextView(ctx);
                cv.setText("· " + authorOf(cm.get("userName")) + ": "
                    + abbrev(strOf(cm.get("contentText")), 80));
                cv.setTextSize(13);
                cv.setTextColor(Color.argb(220, 236, 236, 236));
                cv.setPadding(0, 2, 0, 2);
                layout.addView(cv);
            }
        }

        if (media != null && media.size() > 0) {
            android.widget.Button dlBtn = styleBtn(ctx, "下载全部媒体");
            dlBtn.setTag(Long.valueOf(snsId));
            setClick(dlBtn, "onDownloadMediaClick");
            layout.addView(dlBtn);
        }
        android.widget.Button rpBtn = styleBtn(ctx, "转发这条");
        rpBtn.setTag(Long.valueOf(snsId));
        setClick(rpBtn, "onRepostClick");
        layout.addView(rpBtn);

        android.app.Dialog dlg = new android.app.Dialog(ctx);
        detailDlg = dlg;
        dlg.setContentView(layout, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dlg.show();
        try {
            android.view.Window w = dlg.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
                android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
                int width = (int) (dm.widthPixels * 0.88f);
                int maxWidth = (int) (520 * dm.density);
                if (width > maxWidth) width = maxWidth;
                w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        } catch (Throwable e) {}
    } catch (Throwable t) {
        log("SnsGuard: 详情异常: " + t);
    }
}

// ---------- 下载媒体 ----------

void onDownloadMediaClick(View v) {
    try {
        long snsId = ((Number) v.getTag()).longValue();
        Map detail = getSnsDetail(snsId);
        if (detail == null) {
            toast("详情解析失败");
            return;
        }
        List media = (List) detail.get("media");
        if (media == null || media.size() == 0) {
            toast("这条没有可下载的媒体");
            return;
        }
        String dir = getPluginDir() + "/sns_media/" + snsId;
        new java.io.File(dir).mkdirs();
        int n = 0;
        for (int i = 0; i < media.size(); i++) {
            Map m = (Map) media.get(i);
            String url = strOf(m.get("url"));
            if (url.startsWith("http")) {
                download(url, dir + "/" + i + extOf(url), null, null);
                n++;
            }
            String live = strOf(m.get("liveVideoUrl"));
            if (live.startsWith("http")) {
                download(live, dir + "/" + i + "_live.mp4", null, null);
                n++;
            }
        }
        toast(n > 0
            ? ("已开始下载 " + n + " 个文件,存到插件目录 sns_media/" + snsId)
            : "媒体没有可下载的地址(多半是加密 CDN 地址,已在详情里列出)");
    } catch (Throwable t) {
        log("SnsGuard: 下载媒体异常: " + t);
    }
}

// ---------- 转发(图文复刻;视频类只转文案) ----------

void onRepostClick(View v) {
    try {
        long snsId = ((Number) v.getTag()).longValue();
        Map detail = getSnsDetail(snsId);
        if (detail == null) {
            toast("详情解析失败");
            return;
        }
        String text = strOf(detail.get("text"));
        int ctype = intOf(detail.get("contentType"));
        List media = (List) detail.get("media");
        try {
            if (detailDlg != null) detailDlg.dismiss();
        } catch (Throwable e) {}
        // 视频类(5=视频 15=小视频 19=文章视频 28/36=视频号):只转文案
        if (ctype == 5 || ctype == 15 || ctype == 19 || ctype == 28 || ctype == 36) {
            uploadText(text);
            toast("视频类朋友圈仅转发文案,视频本身未转发");
            return;
        }
        if (media == null || media.size() == 0) {
            uploadText(text);
            toast("已提交转发(纯文字)");
            return;
        }
        String dir = getPluginDir() + "/sns_media/" + snsId;
        new java.io.File(dir).mkdirs();
        int total = 0;
        for (int i = 0; i < media.size(); i++) {
            String url = strOf(((Map) media.get(i)).get("url"));
            if (url.startsWith("http")) total++;
        }
        if (total == 0) {
            uploadText(text);
            toast("媒体无可下载地址,仅转发文案");
            return;
        }
        repostTextField = text;
        repostPathsField = new ArrayList();
        repostDoneField = 0;
        repostTotalField = total;
        int idx = 0;
        for (int i = 0; i < media.size(); i++) {
            String url = strOf(((Map) media.get(i)).get("url"));
            if (!url.startsWith("http")) continue;
            String path = dir + "/repost_" + (idx++) + extOf(url);
            download(url, path, null, new java.util.function.Consumer() {
                void accept(f) {
                    onRepostDownloaded(f);
                }
            });
        }
        toast("正在下载图片,完成后自动转发");
    } catch (Throwable t) {
        log("SnsGuard: 转发异常: " + t);
        toast("转发失败,细节看日志;可先用「下载全部媒体」手动下");
    }
}

void onRepostDownloaded(Object f) {
    try {
        if (f != null) {
            repostPathsField.add(((java.io.File) f).getAbsolutePath());
        }
    } catch (Throwable e) {}
    repostDoneField++;
    if (repostDoneField >= repostTotalField) {
        try {
            if (repostPathsField.size() > 0) {
                uploadTextAndPicList(repostTextField, repostPathsField);
                toast("已提交转发(" + repostPathsField.size() + " 图)");
            } else {
                uploadText(repostTextField);
                toast("图片下载失败,仅转发文案");
            }
        } catch (Throwable t) {
            log("SnsGuard: 转发提交异常: " + t);
        }
    }
}

// ---------- 小面板(设置) ----------

String archiveBtnText() {
    return "朋友圈缓存:" + (isSnsArchiveEnabled() ? "开" : "关");
}

String toastBtnText() {
    return "删除提醒:" + (toastOn ? "开" : "关");
}

void openSettings() {
    try {
        android.app.Activity ctx = getTopActivity();
        if (ctx == null) {
            toast("当前没有可用界面,进微信设置页再试");
            return;
        }
        LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(52, 44, 52, 30);
        layout.setBackground(roundRect(Color.argb(178, 44, 44, 50), 64f));

        TextView title = new TextView(ctx);
        title.setText("朋友圈守护 · 设置");
        title.setTextSize(17);
        title.setTextColor(Color.argb(255, 255, 255, 255));
        title.setPadding(4, 0, 0, 18);
        layout.addView(title);

        archiveBtnField = styleBtn(ctx, archiveBtnText());
        setClick(archiveBtnField, "onArchiveToggleClick");
        layout.addView(archiveBtnField);

        toastBtnField = styleBtn(ctx, toastBtnText());
        setClick(toastBtnField, "onToastToggleClick");
        layout.addView(toastBtnField);

        android.widget.Button pageBtn = styleBtn(ctx, "打开缓存页 →");
        setClick(pageBtn, "onPageJumpClick");
        layout.addView(pageBtn);

        android.widget.Button clearBtn = styleBtn(ctx, "清空已删除");
        setClick(clearBtn, "onClearArchiveClick");
        layout.addView(clearBtn);

        android.widget.Button clearCacheBtn = styleBtn(ctx, "清空缓存");
        setClick(clearCacheBtn, "onClearCacheClick");
        layout.addView(clearCacheBtn);

        android.app.Dialog dlg = new android.app.Dialog(ctx);
        settingsDlg = dlg;
        dlg.setContentView(layout, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dlg.show();
        try {
            android.view.Window w = dlg.getWindow();
            if (w != null) {
                w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
                android.util.DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
                int width = (int) (dm.widthPixels * 0.88f);
                int maxWidth = (int) (520 * dm.density);
                if (width > maxWidth) width = maxWidth;
                w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
        } catch (Throwable e) {}
    } catch (Throwable t) {
        log("SnsGuard: 设置面板异常: " + t);
    }
}

void onArchiveToggleClick(View v) {
    try {
        boolean now = !isSnsArchiveEnabled();
        setSnsArchiveEnabled(now);
        if (archiveBtnField != null) archiveBtnField.setText(archiveBtnText());
        toast("朋友圈缓存已" + (now ? "开启" : "关闭"));
    } catch (Throwable t) {
        log("SnsGuard: 切换缓存开关异常: " + t);
    }
}

void onToastToggleClick(View v) {
    try {
        toastOn = !toastOn;
        putBoolean("toastOn", toastOn);
        if (toastBtnField != null) toastBtnField.setText(toastBtnText());
    } catch (Throwable t) {
        log("SnsGuard: 切换提醒开关异常: " + t);
    }
}

void onClearArchiveClick(View v) {
    try {
        clearDeletedSns();
        toast("已删除记录已清空(未删缓存保留)");
        if (settingsDlg != null) settingsDlg.dismiss();
    } catch (Throwable t) {
        log("SnsGuard: 清空已删除异常: " + t);
    }
}

void onClearCacheClick(View v) {
    try {
        clearSnsCache();
        toast("朋友圈缓存已清空");
        if (settingsDlg != null) settingsDlg.dismiss();
    } catch (Throwable t) {
        log("SnsGuard: 清空缓存异常: " + t);
    }
}

void onPageJumpClick(View v) {
    try {
        if (settingsDlg != null) settingsDlg.dismiss();
    } catch (Throwable e) {}
    openMyPage();
}
