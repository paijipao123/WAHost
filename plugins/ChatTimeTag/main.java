// ============================================================
// 头像下显示时间(WeBox 附带示例插件,第七批)
//
// 效果:聊天页每条消息的头像正下方挂一个小号灰色 TextView,
// 显示该条消息的发送时间(HH:mm)—— 即 WeKit「消息时间增强」
// 一类功能在本宿主上的实现方式:宿主本体不带功能,效果全部
// 由插件经 onBindChatItem 回调完成。
//
// 宿主契约(onBindChatItem(view, msgInfoBean)):
// - 条目 item view 每次绑定(滚动复用重绑)都会触发,回调里
//   只许做轻量 view 操作;本插件全程只做视图树遍历 + 文本
//   更新,不查库不发消息;
// - 同一 item view 会被复用到不同消息上:时间 View 按 item
//   view 的 int-key tag 缓存复用(不重复添加),重绑时只更新
//   文本;找不到头像(如系统消息)时把已挂的时间 View 隐藏,
//   避免残留上一条消息的时间。
//
// 头像定位(启发式,置信度中):微信聊天条目布局无公开 id,
// 按两趟 DFS 找头像 ImageView —— 第一趟按实测尺寸(24–64dp
// 的近正方形,头像的典型形态),第二趟按 LayoutParams 尺寸
// 兜底(条目刚创建尚未测量时)。内容图片一般尺寸更大或非
// 正方形,误中概率低;找不到就跳过本条,不硬挂。
// 时间 View 的落位:头像父容器是 RelativeLayout 时用
// BELOW 规则挂到头像正下方并对齐头像的靠左/靠右规则;
// 父容器是纵向 LinearLayout 时插到头像之后;其他容器形态
// 直接跳过(不乱挂)。
//
// 启停:本插件的启用/禁用即开关(宿主只向已加载插件分发
// 回调)。禁用后已挂上的时间 View 会随条目复用逐渐消失,
// 不做即时清理(同宿主一贯的 best-effort 拆除约定)。
// 语法按原版 BeanShell 写(无 lambda),回调是宿主按方法名
// 直接调用的顶层方法,不需要脚本对象适配。
// ============================================================

import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

// 时间 View 在 item view 上的 tag 键(0x7E 段,与微信自有 R id 错开)
int TIME_TAG_KEY = 0x7E000021;
// 异常只打一次,滚动高频路径上不刷屏
boolean timeTagErrorLogged = false;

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

// 第一趟:按实测尺寸找头像(已布局的条目走这趟)
View findAvatarSized(View v) {
    if (v instanceof ImageView) {
        return isAvatarSized(v, v.getWidth(), v.getHeight()) ? v : null;
    }
    if (v instanceof ViewGroup) {
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View hit = findAvatarSized(g.getChildAt(i));
            if (hit != null) return hit;
        }
    }
    return null;
}

// 第二趟:按 LayoutParams 尺寸兜底(条目刚创建、尚未测量时)
View findAvatarByLayoutParams(View v) {
    if (v instanceof ImageView) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && isAvatarSized(v, lp.width, lp.height)) return v;
        return null;
    }
    if (v instanceof ViewGroup) {
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            View hit = findAvatarByLayoutParams(g.getChildAt(i));
            if (hit != null) return hit;
        }
    }
    return null;
}

View findAvatar(View root) {
    View hit = findAvatarSized(root);
    if (hit != null) return hit;
    return findAvatarByLayoutParams(root);
}

// 造一个时间 TextView 并挂到头像正下方;父容器形态不支持时返回 null(不挂)
TextView buildTimeView(View itemView, View avatar, ViewGroup parent) {
    TextView tv = new TextView(itemView.getContext());
    tv.setTextSize(9);
    tv.setTextColor(Color.GRAY);
    tv.setGravity(Gravity.CENTER);
    int width = avatar.getWidth();
    if (width <= 0) width = ViewGroup.LayoutParams.WRAP_CONTENT;
    if (parent instanceof RelativeLayout) {
        if (avatar.getId() == View.NO_ID) {
            avatar.setId(View.generateViewId());
        }
        RelativeLayout.LayoutParams lp =
            new RelativeLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.addRule(RelativeLayout.BELOW, avatar.getId());
        RelativeLayout.LayoutParams alp = (RelativeLayout.LayoutParams) avatar.getLayoutParams();
        if (alp.getRule(RelativeLayout.ALIGN_PARENT_END) != 0) {
            lp.addRule(RelativeLayout.ALIGN_PARENT_END);
            lp.rightMargin = alp.rightMargin;
        } else {
            lp.addRule(RelativeLayout.ALIGN_PARENT_START);
            lp.leftMargin = alp.leftMargin;
        }
        tv.setLayoutParams(lp);
        parent.addView(tv);
        return tv;
    }
    if (parent instanceof LinearLayout
        && ((LinearLayout) parent).getOrientation() == LinearLayout.VERTICAL) {
        LinearLayout.LayoutParams lp =
            new LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        int idx = parent.indexOfChild(avatar);
        parent.addView(tv, idx + 1, lp);
        return tv;
    }
    return null;
}

void onBindChatItem(Object viewObj, Object bean) {
    try {
        if (viewObj == null || bean == null) return;
        View view = (View) viewObj;
        long createTime = bean.getCreateTime();
        TextView tv = (TextView) view.getTag(TIME_TAG_KEY);
        View avatar = findAvatar(view);
        if (avatar == null || createTime <= 0) {
            // 无头像(系统消息等)或时间异常:藏掉可能残留的时间 View
            if (tv != null) tv.setVisibility(View.GONE);
            return;
        }
        ViewGroup parent = (ViewGroup) avatar.getParent();
        if (parent == null) return;
        if (tv == null || tv.getParent() != parent) {
            // 首次挂载,或条目结构变了(旧时间 View 挂在别的容器上):摘旧建新
            if (tv != null && tv.getParent() != null) {
                ((ViewGroup) tv.getParent()).removeView(tv);
            }
            tv = buildTimeView(view, avatar, parent);
            if (tv == null) return;
            view.setTag(TIME_TAG_KEY, tv);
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
    log("ChatTimeTag: 头像下显示时间已启用(进聊天页滚动查看效果)");
}
