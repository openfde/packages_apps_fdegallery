package com.fde.gallery3d.ui.event;

import android.view.View;

import com.fde.gallery3d.ui.bean.Multimedia;

public interface ViewEvent {
    void onRightEvent(int pos ,int groupPos);

//    void onDeleteEvent(int pos ,String content);

    void onSelectEvent(int pos ,int groupPos,boolean isSelect);

    void onJumpEvent(Multimedia multimedia);

    /**
     * 长按媒体条目触发系统拖拽：把选中的图片 / 视频以 Android 拖拽方式拖出窗口，
     * 可直接拖到微信 / QQ / 桌面等目标发送（仿 DocumentsUI 的文件拖拽）。
     * <p>
     * 默认空实现，各列表页在对应 Presenter / Fragment 中实现。
     *
     * @param anchor    触发长按的条目视图（用于承载拖拽阴影）
     * @param pos       被长按条目的位置
     * @param groupPos  分组下标（普通列表传 0）
     */
    default void onDragStart(View anchor, int pos, int groupPos) {
    }

    /**
     * 带键盘修饰键的单击选中：
     * <ul>
     *   <li>普通单击：只选中当前项，取消其它已选项；</li>
     *   <li>Ctrl + 单击：追加 / 取消单个多选；</li>
     *   <li>Shift + 单击：从上次锚点到当前位置的范围选择。</li>
     * </ul>
     * 默认实现忽略修饰键，走原有 {@link #onSelectEvent(int, int, boolean)} 逻辑。
     *
     * @param ctrlPressed 是否按住 Ctrl
     * @param shiftPressed 是否按住 Shift
     */
    default void onSelectEvent(int pos, int groupPos, boolean isSelect,
                               boolean ctrlPressed, boolean shiftPressed) {
        onSelectEvent(pos, groupPos, isSelect);
    }
}
