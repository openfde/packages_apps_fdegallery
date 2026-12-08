/*
 * Copyright (C) 2018 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.fde.gallery3d.ui.video;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.RecoverableSecurityException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.fde.gallery3d.R;
import com.fde.gallery3d.ui.adapter.VideoListAdapter;
import com.fde.gallery3d.ui.base.BaseFragment;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.event.ViewEvent;
import com.fde.gallery3d.ui.favorite.FavoriteStore;
import com.fde.gallery3d.ui.trash.TrashManager;
import com.fde.gallery3d.ui.utils.DeviceUtils;
import com.fde.gallery3d.ui.utils.FileUtils;
import com.fde.gallery3d.ui.utils.LogTools;
import com.fde.gallery3d.ui.utils.ShareUtils;
import com.fde.gallery3d.ui.view.CustomScrollBarView;
import com.fde.gallery3d.ui.view.MediaDragHelper;
import com.fde.gallery3d.ui.view.RecyclerScrollBinder;
import com.fde.gallery3d.ui.view.RecyclerViewDragSelectHelper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class VideoListPersenter implements ViewEvent, View.OnClickListener {
    Context context;
    View view;
    VideoListAdapter videoListAdapter;
    View layoutBottomBtn;
    RecyclerView recyclerView;
    TextView txtShare;
    TextView txtDelete;
    TextView txtAllSelected;
    TextView txtCancel;
    TextView txtCollect;
    List<Multimedia> list;
    List<Multimedia> delList;
    int numberOfColumns = 3;
    GridLayoutManager gridLayoutManager;
    boolean isAllSelected;

    boolean isShowBottomBtn = false;

    /** Shift 范围选择的锚点（最后一次普通单击 / Ctrl 单击的位置） */
    private int anchorPos = -1;

    // 拖动多选
    private RecyclerViewDragSelectHelper dragSelectHelper;
    private int dragAnchorPos = -1;
    private boolean dragSelect = true;

    View.OnLayoutChangeListener windowLayoutListener;

    BaseFragment baseFragment;

    public VideoListPersenter(BaseFragment baseFragment, View view) {
        this.baseFragment = baseFragment;
        this.view = view;
        context = baseFragment.getActivity();
    }

    public boolean initView() {
        numberOfColumns = DeviceUtils.getShowCount(baseFragment.getActivity());
        recyclerView = (RecyclerView) view.findViewById(R.id.recyclerView);
        layoutBottomBtn = (View) view.findViewById(R.id.layoutBottom);
        txtShare = (TextView) view.findViewById(R.id.txtShare);
        txtDelete = (TextView) view.findViewById(R.id.txtDelete);
        txtAllSelected = (TextView) view.findViewById(R.id.txtAllSelected);
        txtCancel = (TextView) view.findViewById(R.id.txtCancel);
        txtCollect = (TextView) view.findViewById(R.id.txtCollect);
        CustomScrollBarView bar = (CustomScrollBarView) view.findViewById(R.id.scrollBar);
        txtShare.setOnClickListener(this);
        txtDelete.setOnClickListener(this);
        txtAllSelected.setOnClickListener(this);
        txtCancel.setOnClickListener(this);
        txtCollect.setOnClickListener(this);
        int initialWidth = getInitialWindowWidth();
        gridLayoutManager = new GridLayoutManager(context, getSpanCount(initialWidth));
        recyclerView.setLayoutManager(gridLayoutManager);
        // 刷新走 DiffUtil，关闭默认增删/移动动画，避免窗口宽度变化时列表重排抖动。
        recyclerView.setItemAnimator(null);
//        recyclerView.addItemDecoration(new SpacesItemDecoration(2));  // Here 16 is the space size
        list = ((VideoListFragment) baseFragment).getCachedVideos();
        videoListAdapter = new VideoListAdapter(context, list, numberOfColumns, this);
        videoListAdapter.setHasStableIds(true);
        recyclerView.setAdapter(videoListAdapter);
        recyclerView.setNestedScrollingEnabled(false);
        RecyclerScrollBinder.bind(recyclerView, bar);

        // 拖动多选：按住条目不松手划过多个缩略图，连续选中 / 取消选中，并弹出底部操作栏
        dragSelectHelper = new RecyclerViewDragSelectHelper(
                recyclerView, new RecyclerViewDragSelectHelper.Callback() {
                    @Override
                    public void onDragStart(int anchorPosition) {
                        onDragSelectStart(anchorPosition);
                    }

                    @Override
                    public void onDragTo(int position) {
                        onDragSelectTo(position);
                    }

                    @Override
                    public void onDragEnd() {
                        onDragSelectEnd();
                    }

                    @Override
                    public void onDragCancel() {
                        onDragSelectEnd();
                    }
                });

        // adapter 创建后再监听窗口尺寸，否则首次计算会因 adapter 为空而失效
        listenWindowResize();

        // 长按不再弹出底部操作栏：与 MediaGridAdapter 一致（单击选中、双击预览）。
        // 原 onItemTouchListener 会把“长按”识别为 onRightEvent() 切换底部操作栏，已移除。
        // recyclerView.addOnItemTouchListener(new RecyclerView.OnItemTouchListener() { ... });

        return true;
    }

    private void listenWindowResize() {
        View root = baseFragment.getActivity().getWindow().getDecorView();
        windowLayoutListener =
                (v, l, t, r, b, ol, ot, orr, ob) -> onWindowWidthChanged(r - l);
        root.addOnLayoutChangeListener(windowLayoutListener);
        // 立即计算一次，保证首帧就是正确列数 / item 尺寸
        int width = root.getWidth();
        if (width <= 0) {
            width = getInitialWindowWidth();
        }
        onWindowWidthChanged(width);
    }

    private int getInitialWindowWidth() {
        if (baseFragment.getActivity() != null) {
            View decor = baseFragment.getActivity().getWindow().getDecorView();
            if (decor.getWidth() > 0) {
                return decor.getWidth();
            }
        }
        return baseFragment.getResources().getDisplayMetrics().widthPixels;
    }

    private int getSpanCount(int widthPx) {
        int minItemPx = Math.max(1, DeviceUtils.dpToPx(context, 160));
        return Math.max(1, widthPx / minItemPx);
    }

    /**
     * 列表 Fragment 的 View 销毁时释放监听，避免多次创建后残留监听导致重复刷新 / 内存泄漏
     */
    public void release() {
        if (dragSelectHelper != null) {
            dragSelectHelper.detach();
            dragSelectHelper = null;
        }
        if (windowLayoutListener != null && baseFragment.getActivity() != null) {
            try {
                baseFragment.getActivity().getWindow().getDecorView()
                        .removeOnLayoutChangeListener(windowLayoutListener);
            } catch (Exception ignored) {
            }
        }
        windowLayoutListener = null;
    }

    private void onWindowWidthChanged(int widthPx) {
        if (widthPx <= 0 || gridLayoutManager == null || videoListAdapter == null) {
            return;
        }
        int span = getSpanCount(widthPx);
        if (gridLayoutManager.getSpanCount() != span) {
            gridLayoutManager.setSpanCount(span);
        }
        int itemSize = widthPx / span;
        videoListAdapter.updateItemSize(itemSize);
    }

    /**
     * get all video
     *
     * @param context
     */
    public void getAllVideos(Context context) {
        if (list == null || videoListAdapter == null) {
            return;
        }
        List<Multimedia> videos = FileUtils.getAllVideos(context);
        if (videos == null) {
            videos = new ArrayList<>();
        }
        // 用 DiffUtil 只更新真正变化的条目：
        // 删除的项后面往前挪，未变化的项不重新绑定，从而避免切换页面 / 重复刷新时缩略图被反复加载。
        DiffUtil.DiffResult diffResult =
                DiffUtil.calculateDiff(new VideoDiffCallback(list, videos), true);
        list.clear();
        list.addAll(videos);
        diffResult.dispatchUpdatesTo(videoListAdapter);
    }

    /**
     * 比较新旧视频列表：id / 路径判断是否同一条，时间、大小、时长判断内容是否变化。
     * 内容未变化的条目不会重新绑定，缩略图得以保留。
     */
    private static class VideoDiffCallback extends DiffUtil.Callback {

        private final List<Multimedia> oldList;
        private final List<Multimedia> newList;

        VideoDiffCallback(List<Multimedia> oldList, List<Multimedia> newList) {
            this.oldList = oldList;
            this.newList = newList;
        }

        @Override
        public int getOldListSize() {
            return oldList.size();
        }

        @Override
        public int getNewListSize() {
            return newList.size();
        }

        @Override
        public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {
            Multimedia oldItem = oldList.get(oldItemPosition);
            Multimedia newItem = newList.get(newItemPosition);
            if (oldItem.getId() != 0 && oldItem.getId() == newItem.getId()) {
                return true;
            }
            return oldItem.getPath() != null && oldItem.getPath().equals(newItem.getPath());
        }

        @Override
        public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
            Multimedia oldItem = oldList.get(oldItemPosition);
            Multimedia newItem = newList.get(newItemPosition);
            return equals(oldItem.getPath(), newItem.getPath())
                    && oldItem.getDateTaken() == newItem.getDateTaken()
                    && oldItem.getSize() == newItem.getSize()
                    && oldItem.getDuration() == newItem.getDuration();
        }

        private static boolean equals(Object left, Object right) {
            return left == null ? right == null : left.equals(right);
        }
    }

    @Override
    public void onRightEvent(int pos, int groupPos) {
        isShowBottomBtn = !isShowBottomBtn;
        showOrHideBottomBtn(isShowBottomBtn);
    }

    public boolean hideBottomBtn() {
        if(layoutBottomBtn.getVisibility() == View.GONE){
            return false;
        }
        if(layoutBottomBtn !=null){
            showOrHideBottomBtn(false);
        }
        return true;
    }

    public void showOrHideBottomBtn(boolean isShow) {
        isShowBottomBtn = isShow;

        try {
            layoutBottomBtn.setVisibility(isShowBottomBtn ? View.VISIBLE : View.GONE);
        } catch (Exception e) {
            e.printStackTrace();
        }

        if(isShow){
            DeviceUtils.setBottomMargin(recyclerView, DeviceUtils.dpToPx(context, 0));
            updateCollectButtonState();
        }else {
            DeviceUtils.setBottomMargin(recyclerView, DeviceUtils.dpToPx(context, 50));
        }
    }

    @Override
    public void onJumpEvent(Multimedia multimedia) {

    }

    @Override
    public void onSelectEvent(int pos, int groupPos, boolean isSelect) {
        onSelectEvent(pos, groupPos, isSelect, false, false);
    }

    @Override
    public void onSelectEvent(int pos, int groupPos, boolean isSelect,
                              boolean ctrlPressed, boolean shiftPressed) {
        try {
            if (list == null || pos < 0 || pos >= list.size()) {
                return;
            }
            if (ctrlPressed) {
                // Ctrl 单击：只追加/取消当前项，不影响其它已选项
                Multimedia video = list.get(pos);
                video.setSelected(!video.isSelected());
                list.set(pos, video);
                videoListAdapter.notifyItemChanged(pos);
            } else if (shiftPressed) {
                // Shift 单击：选中上次锚点到当前位置之间的所有项（范围选择）
                int anchor = (anchorPos >= 0 && anchorPos < list.size()) ? anchorPos : pos;
                int start = Math.min(anchor, pos);
                int end = Math.max(anchor, pos);
                boolean changed = false;
                for (int i = start; i <= end; i++) {
                    Multimedia video = list.get(i);
                    if (!video.isSelected()) {
                        video.setSelected(true);
                        list.set(i, video);
                        changed = true;
                    }
                }
                if (changed) {
                    videoListAdapter.notifyItemRangeChanged(start, end - start + 1);
                }
            } else {
                // 普通单击：取消其它所有选择，只选中当前项
                boolean changed = false;
                for (int i = 0; i < list.size(); i++) {
                    Multimedia video = list.get(i);
                    boolean shouldSelect = (i == pos);
                    if (video.isSelected() != shouldSelect) {
                        video.setSelected(shouldSelect);
                        list.set(i, video);
                        changed = true;
                    }
                }
                if (changed) {
                    videoListAdapter.notifyDataSetChanged();
                }
            }
            // 普通单击与 Ctrl 单击会重置 Shift 锚点，Shift 选择不移动锚点
            if (!shiftPressed) {
                anchorPos = pos;
            }
            updateBottomBarBySelection();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @Override
    public void onDragStart(View anchor, int pos, int groupPos) {
        if (list == null || pos < 0 || pos >= list.size()) {
            return;
        }
        // 已选中多项时拖动全部选中项，否则只拖动当前这一项（与 DocumentsUI 的选中拖拽一致）。
        List<Multimedia> dragItems = MediaDragHelper.resolveDragItems(list, pos);
        if (dragItems.isEmpty()) {
            return;
        }
        if (dragItems.size() > ShareUtils.MAX_SHARE_COUNT) {
            baseFragment.showShortToast(
                    context.getString(R.string.can_not_choose_too_more));
            return;
        }
        MediaDragHelper.startDrag(anchor, context, dragItems);
    }

    private void updateBottomBarBySelection() {
        updateBottomBarBySelection(false);
    }

    /**
     * 拖动多选：进入拖动模式，起点未被选中则本次划过的条目全部选中；
     * 起点已被选中则本次划过的条目全部取消选中（仿 MIUI 相册）。
     */
    private void onDragSelectStart(int position) {
        if (list == null || position < 0 || position >= list.size()) {
            return;
        }
        dragAnchorPos = position;
        dragSelect = !list.get(position).isSelected();
        applyDragRange(position, position, dragSelect);
        updateBottomBarBySelection();
    }

    private void onDragSelectTo(int position) {
        if (dragAnchorPos < 0 || list == null || position < 0 || position >= list.size()) {
            return;
        }
        applyDragRange(Math.min(dragAnchorPos, position),
                Math.max(dragAnchorPos, position), dragSelect);
    }

    private void onDragSelectEnd() {
        dragAnchorPos = -1;
        updateBottomBarBySelection();
    }

    private void applyDragRange(int start, int end, boolean select) {
        boolean changed = false;
        for (int i = start; i <= end; i++) {
            Multimedia video = list.get(i);
            if (video.isSelected() != select) {
                video.setSelected(select);
                list.set(i, video);
                changed = true;
            }
        }
        if (changed && videoListAdapter != null) {
            videoListAdapter.notifyItemRangeChanged(start, end - start + 1);
        }
    }

    /**
     * @param keepWhenEmpty 为 true 时，取消全选后仍保持底部操作栏显示
     */
    private void updateBottomBarBySelection(boolean keepWhenEmpty) {
        boolean anySelected = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).isSelected()) {
                anySelected = true;
                break;
            }
        }
        boolean show = anySelected || (keepWhenEmpty && isShowBottomBtn);
        if (show != isShowBottomBtn) {
            showOrHideBottomBtn(show);
        }
        if (layoutBottomBtn != null && layoutBottomBtn.getVisibility() == View.VISIBLE) {
            updateCollectButtonState();
        }
    }

    /**
     * 选中项都已收藏时，收藏按钮显示已收藏图标并切换为“取消收藏”文案；
     * 否则显示未收藏图标并切换为“收藏”文案。
     */
    private void updateCollectButtonState() {
        if (txtCollect == null) {
            return;
        }
        boolean hasSelected = false;
        boolean allFavorite = true;
        for (int i = 0; i < list.size(); i++) {
            Multimedia video = list.get(i);
            if (video.isSelected()) {
                hasSelected = true;
                if (!FavoriteStore.isFavorite(context, video.getPath())) {
                    allFavorite = false;
                    break;
                }
            }
        }
        boolean favorite = hasSelected && allFavorite;
        txtCollect.setText(favorite ? R.string.unfavorite : R.string.favorite);
        Drawable drawableTop = context.getDrawable(
                favorite ? R.drawable.ic_favorite : R.drawable.ic_favorite_border);
        drawableTop.setBounds(
                0,
                0,
                drawableTop.getIntrinsicWidth(),
                drawableTop.getIntrinsicHeight());
        txtCollect.setCompoundDrawables(
                null,
                drawableTop,
                null,
                null);
    }

    private void clearAllSelection() {
        isAllSelected = false;
        for (int i = 0; i < list.size(); i++) {
            Multimedia video = list.get(i);
            if (video.isSelected()) {
                video.setSelected(false);
                list.set(i, video);
            }
        }
        videoListAdapter.notifyDataSetChanged();
        txtAllSelected.setText(context.getString(R.string.select_all));
        Drawable drawableTop = context.getDrawable(R.drawable.ic_main_all_selected);
        drawableTop.setBounds(
                0,
                0,
                drawableTop.getIntrinsicWidth(),
                drawableTop.getIntrinsicHeight());
        txtAllSelected.setCompoundDrawables(
                null,
                drawableTop,
                null,
                null);
        showOrHideBottomBtn(false);
    }

    @Override
    public void onClick(View view) {
        int id = view.getId();

        if (id == R.id.txtShare) {
            try {
                List<Multimedia> selectedVideos = new ArrayList<>();

                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).isSelected()) {
                        selectedVideos.add(list.get(i));
                    }
                }

                int size = selectedVideos.size();

                if (size < 1) {
                    baseFragment.showShortToast(
                            context.getString(R.string.can_not_choose_empty));
                    return;
                }

                if (size > ShareUtils.MAX_SHARE_COUNT) {
                    baseFragment.showShortToast(
                            context.getString(R.string.can_not_choose_too_more));
                    return;
                }

                Intent shareIntent = ShareUtils.createShareIntent(context, selectedVideos);
                if (shareIntent != null) {
                    baseFragment.getActivity().startActivity(shareIntent);
                }

            } catch (Exception e) {
                e.printStackTrace();
            }

        } else if (id == R.id.txtDelete) {

            delList = new ArrayList<>();

            for (int i = 0; i < list.size(); i++) {
                Multimedia video = list.get(i);

                if (video.isSelected()) {
                    delList.add(video);
                }
            }

            if (delList.isEmpty()) {
                baseFragment.showShortToast(
                        context.getString(R.string.can_not_choose_empty));
                return;
            }

            AlertDialog.Builder builder =
                    new AlertDialog.Builder(
                            context,
                            com.fde.imageeditlibrary.R.style.RoundedAlertDialog);

            builder.setTitle(R.string.is_move_to_trash);

            builder.setPositiveButton(
                    R.string.ok,
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(
                                DialogInterface dialogInterface,
                                int pos) {

                            deleteVideo();
                        }
                    });

            builder.setNegativeButton(R.string.cancel, null);
            builder.show();

        } else if (id == R.id.txtCollect) {

            List<Multimedia> selectedVideos = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                Multimedia video = list.get(i);
                if (video.isSelected()) {
                    selectedVideos.add(video);
                }
            }

            if (selectedVideos.isEmpty()) {
                baseFragment.showShortToast(
                        context.getString(R.string.can_not_choose_empty));
                return;
            }

            // 选中项已全部收藏时点击为“取消收藏”，否则为“收藏”
            boolean allFavorite = true;
            for (Multimedia video : selectedVideos) {
                if (!FavoriteStore.isFavorite(context, video.getPath())) {
                    allFavorite = false;
                    break;
                }
            }

            int count = 0;
            for (Multimedia video : selectedVideos) {
                boolean done;
                if (allFavorite) {
                    done = FavoriteStore.remove(context, video.getPath());
                } else {
                    done = FavoriteStore.add(context, video);
                }
                if (done) {
                    count++;
                }
            }

            baseFragment.showShortToast(
                    context.getString(allFavorite
                            ? R.string.favorite_removed_count
                            : R.string.favorite_added_count, count));

            updateCollectButtonState();

        } else if (id == R.id.txtAllSelected) {

            isAllSelected = !isAllSelected;

            for (int i = 0; i < list.size(); i++) {
                Multimedia video = list.get(i);
                video.setSelected(isAllSelected);
                list.set(i, video);
            }

            videoListAdapter.notifyDataSetChanged();

            txtAllSelected.setText(
                    isAllSelected
                            ? context.getString(R.string.deselect_all)
                            : context.getString(R.string.select_all));

            Drawable drawableTop =
                    isAllSelected
                            ? context.getDrawable(
                            R.drawable.ic_main_not_selected)
                            : context.getDrawable(
                            R.drawable.ic_main_all_selected);

            drawableTop.setBounds(
                    0,
                    0,
                    drawableTop.getIntrinsicWidth(),
                    drawableTop.getIntrinsicHeight());

            txtAllSelected.setCompoundDrawables(
                    null,
                    drawableTop,
                    null,
                    null);

            updateBottomBarBySelection(!isAllSelected);
            updateCollectButtonState();

        } else if (id == R.id.txtCancel) {

            clearAllSelection();
        }
    }

    @SuppressLint("NewApi")
    public void deleteVideo() {
        if (delList == null || delList.isEmpty() || list == null) {
            return;
        }
        // 移入回收站，代替直接删除
        final int count;
        try {
            count = TrashManager.moveToTrash(context, delList);
        } catch (RecoverableSecurityException e) {
            // 需要系统授权删除：文件已移回原位，弹窗请求授权，授权结果回到 onActivityResult 后重试
            baseFragment.requestConfirmDialog(e);
            return;
        }
        if (count > 0) {
            baseFragment.showShortToast(
                    context.getString(R.string.moved_to_trash_count, count));
        } else {
            baseFragment.showShortToast(
                    context.getString(R.string.move_to_trash_failed));
        }

        // 局部更新：只把被删除项后面的文件向前挪一位，前面的文件保持不变。
        // 不调用 notifyDataSetChanged，避免整表重载导致缩略图重复加载。
        Set<String> deletePaths = new HashSet<>();
        for (Multimedia media : delList) {
            if (media != null && !TextUtils.isEmpty(media.getPath())) {
                deletePaths.add(media.getPath());
            }
        }
        delList.clear();

        if (videoListAdapter == null || deletePaths.isEmpty()) {
            updateBottomBarBySelection();
            return;
        }

        List<Integer> removeIndexes = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (deletePaths.contains(list.get(i).getPath())) {
                removeIndexes.add(i);
            }
        }
        // 从后往前删，索引不会错位
        Collections.sort(removeIndexes, Collections.reverseOrder());
        for (int index : removeIndexes) {
            list.remove(index);
            videoListAdapter.notifyItemRemoved(index);
        }

        isAllSelected = false;
        resetAllSelectedButton();
        updateBottomBarBySelection();
    }

    /**
     * 删除后重置“全选 / 取消全选”按钮文案与图标
     */
    private void resetAllSelectedButton() {
        if (txtAllSelected == null || context == null) {
            return;
        }
        txtAllSelected.setText(context.getString(R.string.select_all));
        Drawable drawableTop = context.getDrawable(R.drawable.ic_main_all_selected);
        if (drawableTop != null) {
            drawableTop.setBounds(
                    0,
                    0,
                    drawableTop.getIntrinsicWidth(),
                    drawableTop.getIntrinsicHeight());
        }
        txtAllSelected.setCompoundDrawables(
                null,
                drawableTop,
                null,
                null);
    }
}
