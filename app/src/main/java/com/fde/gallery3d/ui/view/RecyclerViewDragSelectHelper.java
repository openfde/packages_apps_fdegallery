package com.fde.gallery3d.ui.view;

import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

/**
 * 列表的“拖动多选”手势助手：挂到 RecyclerView 上（{@link RecyclerView.OnItemTouchListener}），
 * 在条目上按住不松手并拖动，划过多个缩略图即连续选中（仿 MIUI 相册 / 桌面文件管理器）。
 * <p>
 * 实现要点：
 * <ol>
 *   <li>ACTION_DOWN 只记录起始条目的位置，并把事件放行给子条目，因此原有单击 / 双击 / Ctrl / Shift
 *       选择语义完全保留；</li>
 *   <li>当位移超过触摸滑移阈值后才进入拖动模式，并通过让 RecyclerView 拦截（{@link #onInterceptTouchEvent}
 *       返回 true）接管后续事件，避免列表自身滚动打断选择；</li>
 *   <li>拖动过程中用 {@link RecyclerView#findChildViewUnder(float, float)} 实时定位当前指针下的条目，
 *       把锚点与当前条目之间的整段都交给回调做范围选择；</li>
 *   <li>松手 / 取消时回调通知页面收起或刷新底部操作栏。</li>
 * </ol>
 * 页面只需在 initView / onCreateView 里创建并监听这三个回调即可，无需改动适配器。
 */
public final class RecyclerViewDragSelectHelper implements RecyclerView.OnItemTouchListener {

    public interface Callback {
        /** 进入拖动模式，并给出起始（锚点）条目的位置。这里应当先选中锚点并弹出底部操作栏。 */
        void onDragStart(int anchorPosition);

        /** 指针滑到新的条目，把锚点到该条目之间的范围交给页面做选择。 */
        void onDragTo(int position);

        /** 松手：刷新 / 收起底部操作栏。 */
        void onDragEnd();

        /** 手势被取消（例如父窗口抢占触摸）时的兜底。 */
        void onDragCancel();
    }

    private final RecyclerView recyclerView;
    private final Callback callback;
    private final int touchSlop;

    private boolean dragging = false;
    private int anchorPosition = -1;
    private int lastReported = -1;
    private float downX;
    private float downY;

    public RecyclerViewDragSelectHelper(@NonNull RecyclerView recyclerView,
                                        @NonNull Callback callback) {
        this.recyclerView = recyclerView;
        this.callback = callback;
        this.touchSlop = ViewConfiguration.get(recyclerView.getContext()).getScaledTouchSlop();
        recyclerView.addOnItemTouchListener(this);
    }

    /** 页面 View 销毁时调用，移除监听避免残留。 */
    public void detach() {
        recyclerView.removeOnItemTouchListener(this);
    }

    private int positionAt(float x, float y) {
        View child = recyclerView.findChildViewUnder(x, y);
        return child == null ? -1 : recyclerView.getChildAdapterPosition(child);
    }

    @Override
    public boolean onInterceptTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
        if (dragging) {
            // 已接管手势，避免 RecyclerView 把它当作滚动
            return true;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = false;
                lastReported = -1;
                downX = e.getX();
                downY = e.getY();
                anchorPosition = positionAt(downX, downY);
                // 放行给子条目，保留单击 / 双击 / 修饰键选择的原有行为
                return false;

            case MotionEvent.ACTION_MOVE:
                if (anchorPosition < 0) {
                    return false;
                }
                float dx = e.getX() - downX;
                float dy = e.getY() - downY;
                if (dx * dx + dy * dy > touchSlop * (float) touchSlop) {
                    // 超过滑移阈值：进入拖动选择模式并拦截后续事件，列表不再滚动
                    dragging = true;
                    callback.onDragStart(anchorPosition);
                    report(e);
                    return true;
                }
                return false;

            default:
                return false;
        }
    }

    @Override
    public void onTouchEvent(@NonNull RecyclerView rv, @NonNull MotionEvent e) {
        if (!dragging) {
            return;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                report(e);
                break;
            case MotionEvent.ACTION_UP:
                dragging = false;
                callback.onDragEnd();
                break;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                callback.onDragCancel();
                break;
            default:
                break;
        }
    }

    private void report(MotionEvent e) {
        int pos = positionAt(e.getX(), e.getY());
        if (pos >= 0 && pos != lastReported) {
            lastReported = pos;
            callback.onDragTo(pos);
        }
    }

    @Override
    public void onRequestDisallowInterceptTouchEvent(boolean disallowIntercept) {
        // 不需要处理
    }
}
