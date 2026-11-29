// ============================================================
// 头像下显示时间(WeBox 附带示例插件,第七批;v4 锚定 MaskLayout)
//
// 真机实证链(2026-11-29 LSPosed_17/18):
// - 头像 = ChattingAvatarImageView,父容器 = MaskLayout
//   (单子视图遮罩布局,整体才是条目里的"头像单元");
// - v1 败因:拿头像的父容器(MaskLayout)当挂载点判类型,
//   不是 RelativeLayout/纵向 LinearLayout,静默跳过;
// - v2 败因:把头像摘出 MaskLayout 包裹,毁了条目布局;
// - v3 败因:8.0.80 的 Mvvm 条目里没有可用的原生 timeTV。
//
// v4 原理(不动头像、不动 MaskLayout):以 MaskLayout 为
// 头像单元,在它所在的条目根容器里新建一个时间 TextView
// 容器锚到它正下方 —— 根容器是 RelativeLayout 时用
// BELOW + 对齐规则;是纵向 LinearLayout 时插到其后;
// 是 FrameLayout 时用边距定位到头像单元左下/右下。
// 条目复用:时间 View 按 item view 的 tag 缓存,重绑只
// 更新文本;单元结构变了就摘旧建新。
// 诊断:前 5 次绑定打根/单元/容器类名与所走分支。
// 语法按原版 BeanShell 写(无 lambda)。
// ============================================================

import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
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

// 找头像:先认类名 ChattingAvatarImageView,再按尺寸兜底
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

TextView buildTimeView(View itemView, View unit, ViewGroup container) {
    TextView tv = new TextView(itemView.getContext());
    tv.setTextSize(9);
    tv.setTextColor(Color.GRAY);
    tv.setGravity(Gravity.CENTER);
    int width = unit.getWidth();
    if (width <= 0) {
        ViewGroup.LayoutParams ulp = unit.getLayoutParams();
        if (ulp != null && ulp.width > 0) width = ulp.width;
        else width = ViewGroup.LayoutParams.WRAP_CONTENT;
    }
    if (container instanceof RelativeLayout) {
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
    if (container instanceof LinearLayout
        && ((LinearLayout) container).getOrientation() == LinearLayout.VERTICAL) {
        LinearLayout.LayoutParams lp =
            new LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        container.addView(tv, container.indexOfChild(unit) + 1, lp);
        return tv;
    }
    if (container instanceof FrameLayout) {
        FrameLayout.LayoutParams lp =
            new FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = unit.getTop() + unit.getHeight();
        lp.leftMargin = unit.getLeft();
        tv.setLayoutParams(lp);
        container.addView(tv);
        return tv;
    }
    return null;
}

void onBindChatItem(Object viewObj, Object bean) {
    try {
        if (viewObj == null || bean == null) return;
        View view = (View) viewObj;
        String rootName = view.getClass().getName();
        if (rootName.contains("RecyclerView") || rootName.contains("ListView")) {
            if (bindDiagCount < 10) {
                bindDiagCount++;
                log("ChatTimeTag 诊断#" + bindDiagCount + ": root=" + rootName + " 是列表本体 -> 跳过");
            }
            return;
        }
        long createTime = 0L;
        try { createTime = bean.getCreateTime(); } catch (Throwable e) {}
        if (createTime <= 0) return;

        View avatar = findAvatar(view);
        boolean diag = bindDiagCount < 10;
        if (avatar == null) {
            if (diag) {
                bindDiagCount++;
                log("ChatTimeTag 诊断#" + bindDiagCount + ": root=" + rootName + " avatar=null -> 跳过");
            }
            return;
        }
        // 头像单元:MaskLayout 整体;不在 MaskLayout 里就用头像本身
        View unit = avatar;
        View p = (View) avatar.getParent();
        if (p != null && p.getClass().getName().contains("MaskLayout")) unit = p;
        ViewGroup container = (ViewGroup) unit.getParent();
        if (container == null) return;

        TextView tv = null;
        Object cached = null;
        try { cached = view.getTag(TIME_TAG_KEY); } catch (Throwable e) {}
        if (cached instanceof TextView && ((TextView) cached).getParent() == container) {
            tv = (TextView) cached;
        } else {
            if (cached instanceof TextView && ((TextView) cached).getParent() != null) {
                ((ViewGroup) ((TextView) cached).getParent()).removeView((TextView) cached);
            }
            tv = buildTimeView(view, unit, container);
            if (tv == null) {
                if (diag) {
                    bindDiagCount++;
                    log("ChatTimeTag 诊断#" + bindDiagCount + ": container="
                        + container.getClass().getName() + " 不支持挂载 -> 跳过");
                }
                return;
            }
            try { view.setTag(TIME_TAG_KEY, tv); } catch (Throwable e) {}
            if (!timeTagMountedLogged) {
                timeTagMountedLogged = true;
                log("ChatTimeTag: 已挂载 container=" + container.getClass().getName()
                    + " unit=" + unit.getClass().getName());
            }
        }
        if (diag) {
            bindDiagCount++;
            log("ChatTimeTag 诊断#" + bindDiagCount + ": root=" + rootName
                + " unit=" + unit.getClass().getName()
                + " container=" + container.getClass().getName() + " -> 已更新");
        }
        tv.setText(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(createTime)));
        tv.setVisibility(View.VISIBLE);
    } catch (Throwable t) {
        if (!timeTagErrorLogged) {
            timeTagErrorLogged = true;
            log("ChatTimeTag: 处理条目异常(只打一次): " + t);
        }
    }
}

void onLoad() {
    log("ChatTimeTag: 头像下显示时间已启用 v5(锚定MaskLayout下方建容器,全路径诊断)");
}
