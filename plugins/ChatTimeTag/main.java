// ============================================================
// 头像下显示时间(WeBox 附带示例插件,第七批;v6 包裹头像单元)
//
// 真机实证链(2026-11-29 LSPosed_17~22):
// - 头像 = ChattingAvatarImageView,父容器 = MaskLayout,
//   MaskLayout 整体是条目里的"头像单元";
// - 宿主旧版 rootViewOf 取错根 View(选中列表本体
//   RecyclerView),已在宿主 bb9c661 修复为优先 itemView;
// - 条目主类型:根 = LinearLayout,头像单元的容器是横向
//   LinearLayout 行(头像+气泡并排),v4/v5 的"锚到根容器
//   下方"对横向行不适用;少数条目根是 RelativeLayout,
//   锚定法可挂载。
//
// v6 原理(用户点题:不动头像,在头像下面建容器):
// - 容器是 RelativeLayout:沿用锚定法,新建 TextView 以
//   BELOW 规则挂到头像单元正下方;
// - 其他容器(横向行等):把头像单元整体套一个纵向
//   LinearLayout —— 单元在上、时间 TextView 在下,套壳
//   占回单元原来的位置与 LayoutParams。注意套的是
//   MaskLayout 整体,绝不拆它和头像(v2 的教训)。
// 条目复用:时间 View 按头像单元的 tag 缓存,重绑只更新
// 文本;结构变了就摘旧重挂。无头像的条目(系统消息)跳过。
// 语法按原版 BeanShell 写(无 lambda)。
// ============================================================

import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

int TIME_TAG_KEY = 0x7E000021;
boolean timeTagErrorLogged = false;
boolean timeTagMountedLogged = false;
int bindDiagCount = 0;

// 设置面板可调参数(openSettings 修改,存插件 config.prop)
String timeFormat = "HH:mm:ss";
int timeSize = 8;

float dp(View v, float value) {
    return value * v.getResources().getDisplayMetrics().density;
}

boolean isAvatarSized(View v, int w, int h) {
    if (w <= 0 || h <= 0) return false;
    float minPx = dp(v, 24);
    float maxPx = dp(v, 64);
    return w >= minPx && w <= maxPx && h >= minPx && h <= maxPx
        && Math.abs(w - h) <= dp(v, 4);
}

View findAvatar(View v) {
    if (v.getClass().getName().contains("ChattingAvatarImageView")) return v;
    if (v instanceof android.widget.ImageView
        && isAvatarSized(v, v.getWidth(), v.getHeight())) return v;
    if (v instanceof ViewGroup) {
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View hit = findAvatar(g.getChildAt(i));
            if (hit != null) return hit;
        }
    }
    return null;
}

TextView newTimeView(View itemView, long createTime) {
    TextView tv = new TextView(itemView.getContext());
    tv.setTextSize(timeSize);
    tv.setTextColor(Color.GRAY);
    tv.setGravity(Gravity.CENTER);
    tv.setText(new SimpleDateFormat(timeFormat, Locale.getDefault()).format(new Date(createTime)));
    return tv;
}

// 路线一:RelativeLayout 容器 —— BELOW 锚定
TextView mountByAnchor(View itemView, View unit, ViewGroup container, long createTime) {
    TextView tv = newTimeView(itemView, createTime);
    int width = unit.getWidth();
    if (width <= 0) {
        ViewGroup.LayoutParams ulp = unit.getLayoutParams();
        if (ulp != null && ulp.width > 0) width = ulp.width;
        else width = ViewGroup.LayoutParams.WRAP_CONTENT;
    }
    if (unit.getId() == View.NO_ID) unit.setId(View.generateViewId());
    RelativeLayout.LayoutParams lp =
        new RelativeLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
    lp.addRule(RelativeLayout.BELOW, unit.getId());
    ViewGroup.LayoutParams raw = unit.getLayoutParams();
    if (raw instanceof RelativeLayout.LayoutParams) {
        RelativeLayout.LayoutParams ulp = (RelativeLayout.LayoutParams) raw;
        if (ulp.getRule(RelativeLayout.ALIGN_PARENT_END) != 0
            || ulp.getRule(RelativeLayout.ALIGN_PARENT_RIGHT) != 0) {
            lp.addRule(RelativeLayout.ALIGN_PARENT_END);
            lp.rightMargin = ulp.rightMargin;
        } else {
            lp.addRule(RelativeLayout.ALIGN_PARENT_START);
            lp.leftMargin = ulp.leftMargin;
        }
    }
    tv.setLayoutParams(lp);
    container.addView(tv);
    return tv;
}

// 路线二:其他容器 —— 套壳(单元在上,时间在下),壳占回原位。
// v6 教训:壳直接继承单元的 LayoutParams 时,单元高度多半是
// 定值(头像尺寸),壳被锁死在头像高度内,时间行被挤没。
// v7:壳高改 WRAP_CONTENT 让它能长高;单元在壳内保留原定值尺寸。
TextView mountByWrap(View itemView, View unit, ViewGroup container, long createTime) {
    int idx = container.indexOfChild(unit);
    ViewGroup.LayoutParams ulp = unit.getLayoutParams();
    container.removeView(unit);
    LinearLayout wrap = new LinearLayout(itemView.getContext());
    wrap.setOrientation(LinearLayout.VERTICAL);
    wrap.setGravity(Gravity.CENTER_HORIZONTAL);
    LinearLayout.LayoutParams wlp;
    if (ulp instanceof LinearLayout.LayoutParams) {
        wlp = new LinearLayout.LayoutParams((LinearLayout.LayoutParams) ulp);
    } else if (ulp != null) {
        wlp = new LinearLayout.LayoutParams(ulp);
    } else {
        wlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }
    wlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
    wrap.setLayoutParams(wlp);
    int uw = (ulp != null && ulp.width > 0) ? ulp.width : ViewGroup.LayoutParams.WRAP_CONTENT;
    int uh = (ulp != null && ulp.height > 0) ? ulp.height : ViewGroup.LayoutParams.WRAP_CONTENT;
    wrap.addView(unit, new LinearLayout.LayoutParams(uw, uh));
    TextView tv = newTimeView(itemView, createTime);
    wrap.addView(tv, new LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    container.addView(wrap, idx);
    if (!timeTagMountedLogged) {
        log("ChatTimeTag: 套壳参数 unitLp=" + (ulp == null ? "null" : (ulp.width + "x" + ulp.height))
            + " unitMeasured=" + unit.getWidth() + "x" + unit.getHeight());
    }
    return tv;
}

void onBindChatItem(Object viewObj, Object bean) {
    try {
        if (viewObj == null || bean == null) return;
        View view = (View) viewObj;
        String rootName = view.getClass().getName();
        if (rootName.contains("RecyclerView") || rootName.contains("ListView")) return;
        long createTime = 0L;
        try { createTime = bean.getCreateTime(); } catch (Throwable e) {}
        if (createTime <= 0) return;

        View avatar = findAvatar(view);
        if (avatar == null) return;
        // 头像单元:MaskLayout 整体;不在 MaskLayout 里就用头像本身
        View unit = avatar;
        View p = (View) avatar.getParent();
        if (p != null && p.getClass().getName().contains("MaskLayout")) unit = p;
        ViewGroup container = (ViewGroup) unit.getParent();
        if (container == null) return;

        // 已挂载(单元 tag 里存着时间 View 且它还挂在树上):只更新文本
        Object cached = null;
        try { cached = unit.getTag(TIME_TAG_KEY); } catch (Throwable e) {}
        if (cached instanceof TextView) {
            TextView old = (TextView) cached;
            if (old.getParent() != null) {
                old.setText(new SimpleDateFormat(timeFormat, Locale.getDefault()).format(new Date(createTime)));
                old.setTextSize(timeSize);
                old.setVisibility(View.VISIBLE);
                return;
            }
        }

        TextView tv;
        String route;
        if (container instanceof RelativeLayout) {
            tv = mountByAnchor(view, unit, container, createTime);
            route = "anchor";
        } else {
            tv = mountByWrap(view, unit, container, createTime);
            route = "wrap";
        }
        try { unit.setTag(TIME_TAG_KEY, tv); } catch (Throwable e) {}
        if (!timeTagMountedLogged) {
            timeTagMountedLogged = true;
            log("ChatTimeTag: 已挂载 route=" + route
                + " container=" + container.getClass().getName()
                + " unit=" + unit.getClass().getName());
        }
        if (bindDiagCount < 5) {
            bindDiagCount++;
            log("ChatTimeTag 诊断#" + bindDiagCount + ": root=" + rootName
                + " route=" + route + " container=" + container.getClass().getName());
        }
    } catch (Throwable t) {
        if (!timeTagErrorLogged) {
            timeTagErrorLogged = true;
            log("ChatTimeTag: 处理条目异常(只打一次): " + t);
        }
    }
}

void onLoad() {
    timeFormat = getString("time_format", "HH:mm:ss");
    timeSize = getInt("time_size", 8);
    log("ChatTimeTag: 头像下显示时间已启用 v10(格式=" + timeFormat + " 字号=" + timeSize + ")");
}

// 设置面板控件(脚本级字段,onClick 里按身份分发)
settingsDlg = null;

android.widget.Button fmtBtnField = null;
android.widget.Button sizeBtnField = null;
android.widget.EditText sizeInputField = null;

String fmtBtnText() {
    return "时间格式:" + ("HH:mm:ss".equals(timeFormat) ? "精确到秒" : "只到分钟") + "(点按切换)";
}

String sizeBtnText() {
    return "保存字号";
}

// 设置面板点击:经宿主 setClick 挂 Java 侧监听器回调本方法。
// 不能用 (View.OnClickListener) this:Android 上 Proxy 分发时
// interpreter 为 null,方法内一赋值就 NPE 把微信带崩(真机实证)。
void onFmtClick(View v) {
    try {
        timeFormat = "HH:mm:ss".equals(timeFormat) ? "HH:mm" : "HH:mm:ss";
        putString("time_format", timeFormat);
        fmtBtnField.setText(fmtBtnText());
        toast("已保存,滚动聊天页生效");
    } catch (Throwable t) {
        log("ChatTimeTag: 格式切换异常: " + t);
    }
}

void onSizeClick(View v) {
    try {
        // 字号走输入框:解析数字,夹在 6~20,非法输入提示重填
        String raw = sizeInputField == null ? "" : sizeInputField.getText().toString().trim();
        int parsed = -1;
        try { parsed = Integer.parseInt(raw); } catch (Throwable e) {}
        if (parsed < 6 || parsed > 20) {
            toast("字号填 6~20 的数字");
            return;
        }
        timeSize = parsed;
        putInt("time_size", timeSize);
        toast("已保存,滚动聊天页生效");
    } catch (Throwable t) {
        log("ChatTimeTag: 字号保存异常: " + t);
    }
}

// 圆角矩形背景(液态玻璃:半透明填充 + 大圆角 + 高光描边模拟玻璃边缘)
android.graphics.drawable.Drawable roundRect(int color, float radius) {
    android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
    d.setColor(color);
    d.setCornerRadius(radius);
    d.setStroke(2, Color.argb(110, 255, 255, 255));
    return d;
}

android.widget.Button stylePanelButton(android.app.Activity ctx, String text) {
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

// 设置界面内容构建(openSettings 面板与 onCreatePage 整页共用
// 同一套控件,两条路看到的设置项一致)。
android.view.View buildSettingsView(android.app.Activity ctx) {
    LinearLayout layout = new LinearLayout(ctx);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(52, 44, 52, 30);
        layout.setBackground(roundRect(Color.argb(178, 44, 44, 50), 64f));

        TextView title = new TextView(ctx);
        title.setText("头像时间 · 设置");
        title.setTextSize(17);
        title.setTextColor(Color.argb(255, 255, 255, 255));
        title.setPadding(4, 0, 0, 18);
        layout.addView(title);

        fmtBtnField = stylePanelButton(ctx, fmtBtnText());
        setClick(fmtBtnField, "onFmtClick");
        layout.addView(fmtBtnField);

        // 字号:一行「标签 + 输入框」,自己填数字,不再点按轮换
        LinearLayout sizeRow = new LinearLayout(ctx);
        sizeRow.setOrientation(LinearLayout.HORIZONTAL);
        sizeRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(4, 16, 4, 4);
        sizeRow.setLayoutParams(rowLp);
        TextView sizeLabel = new TextView(ctx);
        sizeLabel.setText("字号");
        sizeLabel.setTextSize(15);
        sizeLabel.setTextColor(Color.argb(255, 236, 236, 236));
        sizeRow.addView(sizeLabel);
        sizeInputField = new android.widget.EditText(ctx);
        sizeInputField.setText("" + timeSize);
        sizeInputField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        sizeInputField.setTextSize(15);
        sizeInputField.setTextColor(Color.argb(255, 255, 255, 255));
        sizeInputField.setHintTextColor(Color.argb(140, 255, 255, 255));
        sizeInputField.setBackground(roundRect(Color.argb(56, 255, 255, 255), 36f));
        sizeInputField.setPadding(28, 18, 28, 18);
        sizeInputField.setSingleLine(true);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        inputLp.setMargins(24, 0, 0, 0);
        sizeInputField.setLayoutParams(inputLp);
        sizeRow.addView(sizeInputField);
        layout.addView(sizeRow);

        sizeBtnField = stylePanelButton(ctx, sizeBtnText());
        setClick(sizeBtnField, "onSizeClick");
        layout.addView(sizeBtnField);

        return layout;
}

// 插件自己的设置面板:宿主只负责在点「设置」时调用本方法,
// 面板样式与内容全由插件决定(WA 同名约定 openSettings)。
// v10 换皮:深色半透明圆角面板 + 窗后高斯模糊(API 31+),
// 按钮自绘圆角,不再用原生灰按钮。点击监听走宿主 setClick
// (Java 侧监听器回调脚本方法),别用 (View.OnClickListener) this,
// 那条路在 Android 上一赋值就 NPE 闪退。
void openSettings() {
    try {
        android.app.Activity ctx = getTopActivity();
        if (ctx == null) {
            toast("当前没有可用界面,进微信设置页再试");
            return;
        }
        android.view.View layout = buildSettingsView(ctx);
        // 双模式演示:小面板底部加一个「整页界面 →」按钮,点了关掉
        // 本面板再调 openMyPage() 跳宿主整页(面板弹窗的窗口层级
        // 在整页之上,不先关会盖住整页)。
        android.widget.Button pageBtn = stylePanelButton(ctx, "整页界面 →");
        setClick(pageBtn, "onPageJumpClick");
        ((android.widget.LinearLayout) layout).addView(pageBtn);

        // 不用 AlertDialog:它的系统外框自带内边距与最小宽度,
        // 宽度不可控(真机实证面板被撑满屏)。改用裸 Dialog +
        // setContentView,宽度按当前窗口自适应(宿主管理弹窗同法)。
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
                int winWidth = 0;
                try {
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        android.view.WindowManager wm = (android.view.WindowManager)
                            ctx.getSystemService(android.content.Context.WINDOW_SERVICE);
                        winWidth = wm.getCurrentWindowMetrics().getBounds().width();
                    }
                } catch (Throwable e) {}
                if (winWidth <= 0) winWidth = dm.widthPixels;
                int width = (int) (winWidth * 0.88f);
                int maxWidth = (int) (520 * dm.density);
                if (width > maxWidth) width = maxWidth;
                w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    // 模糊半径只能走 LayoutParams:Window 根本没有
                    // setBlurBehindRadius 方法,调它会抛 EvalError 穿透
                    // 脚本 catch、连累宿主把 openSettings 判成失败。
                    w.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
                    android.view.WindowManager.LayoutParams lp2 = w.getAttributes();
                    lp2.blurBehindRadius = 90;
                    lp2.dimAmount = 0.15f;
                    w.setAttributes(lp2);
                }
            }
        } catch (Throwable e) {}
    } catch (Throwable t) {
        log("ChatTimeTag: 设置面板异常: " + t);
    }
}

// 「整页界面 →」按钮(宿主 setClick 约定,方法名回调):先关掉
// 小面板,再请宿主打开本插件的整页界面。
void onPageJumpClick(View v) {
    try {
        if (settingsDlg != null) settingsDlg.dismiss();
    } catch (Throwable e) {}
    openMyPage();
}

// 整页界面(第九批 H):插件只写 onCreatePage 时点「设置」直接开
// 整页;与 openSettings 并存时先开小面板,面板里调 openMyPage()
// 跳过来。宿主提供全屏真页面(标题栏显示插件名 + 返回),
// 内容与 openSettings 面板共用 buildSettingsView。
android.view.View onCreatePage() {
    try {
        android.app.Activity ctx = getTopActivity();
        log("ChatTimeTag: onCreatePage 被调用 ctx=" + ctx);
        if (ctx == null) return null;
        return buildSettingsView(ctx);
    } catch (Throwable t) {
        log("ChatTimeTag: 整页界面异常: " + t);
        return null;
    }
}
