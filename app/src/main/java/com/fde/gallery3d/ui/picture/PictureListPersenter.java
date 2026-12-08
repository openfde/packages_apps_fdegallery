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
package com.fde.gallery3d.ui.picture;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.RecoverableSecurityException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.drawable.Drawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.fde.gallery3d.R;
import com.fde.gallery3d.ui.PicturePreviewActivity;
import com.fde.gallery3d.ui.adapter.PictureListAdapter;
import com.fde.gallery3d.ui.base.BaseFragment;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.event.ViewEvent;
import com.fde.gallery3d.ui.favorite.FavoriteStore;
import com.fde.gallery3d.ui.trash.TrashManager;
import com.fde.gallery3d.ui.utils.DeviceUtils;
import com.fde.gallery3d.ui.utils.FileUtils;
import com.fde.gallery3d.ui.utils.LogTools;
import com.fde.gallery3d.ui.utils.SPUtils;
import com.fde.gallery3d.ui.utils.ShareUtils;
import com.fde.gallery3d.ui.view.CustomScrollBarView;
import com.fde.gallery3d.ui.view.MediaDragHelper;
import com.fde.gallery3d.ui.view.RecyclerScrollBinder;
import com.fde.gallery3d.ui.view.RecyclerViewDragSelectHelper;

import java.util.ArrayList;
import java.util.List;

public class PictureListPersenter implements ViewEvent, View.OnClickListener {
    Context context;
    View view;



    PictureListAdapter pictureListAdapter;
    RecyclerView recyclerView;
    List<Multimedia> list;
    List<Multimedia> delList;

    View layoutBottomBtn;
    TextView txtShare;
    TextView txtDelete;
    TextView txtAllSelected;
    TextView txtCancel;
    TextView txtCollect;
    boolean isAllSelected;
    boolean isShowBottomBtn = false;

    /** Shift 范围选择的锚点（最后一次普通单击 / Ctrl 单击的位置，越界时取当前选中项） */
    private int anchorPos = -1;

    // 拖动多选
    private RecyclerViewDragSelectHelper dragSelectHelper;
    /** 拖动选择的起始锚点位置（固定为起点的下标） */
    private int dragAnchorPos = -1;
    /** 本次拖动要设置的选中态：起点未选中 -> 划过即选中(true)；起点已选中 -> 划过即取消选中(false) */
    private boolean dragSelect = true;

    int numberOfColumns = 3;


    BaseFragment baseFragment;

    GridLayoutManager gridLayoutManager;
    View.OnLayoutChangeListener windowLayoutListener;

    public PictureListPersenter(BaseFragment baseFragment, View view) {
        this.baseFragment = baseFragment;
        this.view = view;
        context = baseFragment.requireActivity();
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
        CustomScrollBarView bar = (CustomScrollBarView)view.findViewById(R.id.scrollBar);
        txtShare.setOnClickListener(this);
        txtAllSelected.setOnClickListener(this);
        txtDelete.setOnClickListener(this);
        txtCancel.setOnClickListener(this);
        txtCollect.setOnClickListener(this);
        // 首帧就使用正确的列数：不要硬编码 3 列再等窗口布局回调修正，
        // 否则列表会先按 3 列铺一遍，再整体重排成实际列数，产生明显抖动。
        gridLayoutManager = new GridLayoutManager(context, getSpanCount(getInitialWindowWidth()));
        recyclerView.setLayoutManager(gridLayoutManager);

        // 列表刷新全部通过 DiffUtil 做局部更新，不需要默认的增删/移动动画；
        // 关掉动画可以避免列数或窗口宽度变化时整屏条目来回移动。
        recyclerView.setItemAnimator(null);
        recyclerView.setNestedScrollingEnabled(false);

        // 复用缓存列表：View 因左侧导航切换被销毁后重建时，adapter 一挂上就有数据，
        // 不会先空白再整体插入，缩略图和滚动位置也能立即恢复。
        if (baseFragment instanceof PictureListFragment) {
            list = ((PictureListFragment) baseFragment).getCachedImages();
            // 底部操作栏随 View 重建回到隐藏状态，缓存里的选中态也要清掉，
            // 避免出现“有选中项但没有操作栏”的不一致状态。
            for (Multimedia media : list) {
                media.setSelected(false);
            }
        } else {
            list = new ArrayList<>();
        }
        pictureListAdapter = new PictureListAdapter(context, list, numberOfColumns, this);
        pictureListAdapter.setHasStableIds(true);
        recyclerView.setAdapter(pictureListAdapter);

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

        // 必须在 adapter 创建之后再监听/计算，否则 onWindowWidthChanged 会因
        // pictureListAdapter == null 直接返回，首帧仍然停留在 3 列。
        listenWindowResize();

        // 长按不再弹出底部操作栏：与 MediaGridAdapter 一致（单击选中、双击预览）。
        // 原 onItemTouchListener 会把“长按”识别为 onRightEvent() 切换底部操作栏，已移除。
        // recyclerView.addOnItemTouchListener(new RecyclerView.OnItemTouchListener() { ... });

        return true;
    }

    private void listenWindowResize() {
        View root = baseFragment.getActivity().getWindow().getDecorView();
        windowLayoutListener = (v, l, t, r, b, ol, ot, orr, ob) -> onWindowWidthChanged(r - l);
        root.addOnLayoutChangeListener(windowLayoutListener);
        // 立即按当前窗口宽度计算一次，避免首帧 itemSize / 列数为 0 或默认值
        int width = root.getWidth();
        if (width <= 0) {
            width = getInitialWindowWidth();
        }
        onWindowWidthChanged(width);
    }

    /**
     * onCreateView 阶段窗口通常还没有完成布局，decorView.getWidth() 可能为 0。
     * 此时退回到当前窗口的显示宽度（freeform 窗口下是窗口宽度，不是整块屏幕），
     * 保证第一帧就按最终宽度计算列数。
     */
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
     * 列表 Fragment 的 View 销毁时释放监听，避免多次创建后残留监听导致重复刷新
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
        if (widthPx <= 0 || gridLayoutManager == null || pictureListAdapter == null) {
            return;
        }
        int span = getSpanCount(widthPx);
        if (gridLayoutManager.getSpanCount() != span) {
            gridLayoutManager.setSpanCount(span);
        }
        int itemSize = widthPx / span;
        pictureListAdapter.updateItemSize(itemSize);
    }

    /***
     * get all picture
     * @param context
     */
    public void getAllImages(Context context) {
        if (list == null) {
            return;
        }
        List<Multimedia> images = FileUtils.getAllImages(context);
        if (pictureListAdapter == null) {
            LogTools.i("pictureListAdapter is null");
            return;
        }
        // 用 DiffUtil 只更新真正变化的条目，避免整表重新绑定/重新加载缩略图
        DiffUtil.DiffResult diffResult =
                DiffUtil.calculateDiff(new MediaDiffCallback(list, images), true);
        list.clear();
        list.addAll(images);
        diffResult.dispatchUpdatesTo(pictureListAdapter);
    }

    /**
     * 预览页修改了某张图片后，强制只重新绑定这一条，让缩略图立即刷新
     */
    public void notifyImageChanged(String path) {
        if (path == null || pictureListAdapter == null || list == null) {
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            if (path.equals(list.get(i).getPath())) {
                pictureListAdapter.notifyItemChanged(i);
                return;
            }
        }
    }

    /**
     * 比较新旧图片列表：id / 路径判断是否同一条，时间、大小、尺寸判断内容是否变化
     */
    private static class MediaDiffCallback extends DiffUtil.Callback {

        private final List<Multimedia> oldList;
        private final List<Multimedia> newList;

        MediaDiffCallback(List<Multimedia> oldList, List<Multimedia> newList) {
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
                    && oldItem.getWidth() == newItem.getWidth()
                    && oldItem.getHeight() == newItem.getHeight();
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

    public boolean hideBottomBtn() {
        if(layoutBottomBtn.getVisibility() == View.GONE){
            return false;
        }
        if(layoutBottomBtn !=null){
            showOrHideBottomBtn(false);
        }
        return true;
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
                Multimedia picture = list.get(pos);
                picture.setSelected(!picture.isSelected());
                list.set(pos, picture);
                pictureListAdapter.notifyItemChanged(pos);
            } else if (shiftPressed) {
                // Shift 单击：选中上次锚点到当前位置之间的所有项（范围选择）
                int anchor = (anchorPos >= 0 && anchorPos < list.size()) ? anchorPos : pos;
                int start = Math.min(anchor, pos);
                int end = Math.max(anchor, pos);
                boolean changed = false;
                for (int i = start; i <= end; i++) {
                    Multimedia picture = list.get(i);
                    if (!picture.isSelected()) {
                        picture.setSelected(true);
                        list.set(i, picture);
                        changed = true;
                    }
                }
                if (changed) {
                    pictureListAdapter.notifyItemRangeChanged(start, end - start + 1);
                }
            } else {
                // 普通单击：取消其它所有选择，只选中当前项
                boolean changed = false;
                for (int i = 0; i < list.size(); i++) {
                    Multimedia picture = list.get(i);
                    boolean shouldSelect = (i == pos);
                    if (picture.isSelected() != shouldSelect) {
                        picture.setSelected(shouldSelect);
                        list.set(i, picture);
                        changed = true;
                    }
                }
                if (changed) {
                    pictureListAdapter.notifyDataSetChanged();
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
            Multimedia picture = list.get(i);
            if (picture.isSelected() != select) {
                picture.setSelected(select);
                list.set(i, picture);
                changed = true;
            }
        }
        if (changed && pictureListAdapter != null) {
            pictureListAdapter.notifyItemRangeChanged(start, end - start + 1);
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
            Multimedia picture = list.get(i);
            if (picture.isSelected()) {
                hasSelected = true;
                if (!FavoriteStore.isFavorite(context, picture.getPath())) {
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
            Multimedia picture = list.get(i);
            if (picture.isSelected()) {
                picture.setSelected(false);
                list.set(i, picture);
            }
        }
        pictureListAdapter.notifyDataSetChanged();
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
    public void onJumpEvent(Multimedia picture) {
        SPUtils.putUserInfo(context, "curPicPath", picture.getPath());
        // 双击图片：以覆盖层方式打开预览，列表自身的 View / 滚动位置保持不变
        try {
            PicturePreviewFragment.open(baseFragment, picture);
        } catch (Exception e) {
            // 兜底：不在 Fragment 容器中时，仍然用 Activity 打开
            e.printStackTrace();
            Intent intent = new Intent();
            intent.putExtra(PicturePreviewFragment.ARG_PICTURE, picture);
            intent.setClass(context, PicturePreviewActivity.class);
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            baseFragment.getActivity().startActivity(intent);
        }
    }



    @Override
    public void onClick(View view) {
        int id = view.getId();

        if (id == R.id.txtShare) {
            try {
                List<Multimedia> selectedImages = new ArrayList<>();
                for (int i = 0; i < list.size(); i++) {
                    if (list.get(i).isSelected()) {
                        selectedImages.add(list.get(i));
                    }
                }

                int size = selectedImages.size();

                if (size < 1) {
                    baseFragment.showShortToast(
                            context.getString(R.string.can_not_choose_empty));
                    return;
                } else if (size > ShareUtils.MAX_SHARE_COUNT) {
                    baseFragment.showShortToast(
                            context.getString(R.string.can_not_choose_too_more));
                    return;
                }

                Intent shareIntent = ShareUtils.createShareIntent(context, selectedImages);
                if (shareIntent != null) {
                    baseFragment.getActivity().startActivity(shareIntent);
                }

            } catch (Exception e) {
                e.printStackTrace();
            }

        } else if (id == R.id.txtDelete) {

            List<Multimedia> tempList = new ArrayList<>();
            delList = new ArrayList<>();

            for (int i = 0; i < list.size(); i++) {
                Multimedia picture = list.get(i);

                if (picture.isSelected()) {
                    delList.add(picture);
                } else {
                    tempList.add(picture);
                }
            }

            if (delList == null || delList.size() < 1) {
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

                            list.clear();
                            list.addAll(tempList);
                            deleteImage();
                        }
                    });

            builder.setNegativeButton(R.string.cancel, null);
            builder.show();

        } else if (id == R.id.txtCollect) {

            List<Multimedia> selectedImages = new ArrayList<>();
            for (int i = 0; i < list.size(); i++) {
                Multimedia picture = list.get(i);
                if (picture.isSelected()) {
                    selectedImages.add(picture);
                }
            }

            if (selectedImages.isEmpty()) {
                baseFragment.showShortToast(
                        context.getString(R.string.can_not_choose_empty));
                return;
            }

            // 选中项已全部收藏时点击为“取消收藏”，否则为“收藏”
            boolean allFavorite = true;
            for (Multimedia picture : selectedImages) {
                if (!FavoriteStore.isFavorite(context, picture.getPath())) {
                    allFavorite = false;
                    break;
                }
            }

            int count = 0;
            for (Multimedia picture : selectedImages) {
                boolean done;
                if (allFavorite) {
                    done = FavoriteStore.remove(context, picture.getPath());
                } else {
                    done = FavoriteStore.add(context, picture);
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
                Multimedia picture = list.get(i);
                picture.setSelected(isAllSelected);
                list.set(i, picture);
            }

            pictureListAdapter.notifyDataSetChanged();

            txtAllSelected.setText(
                    isAllSelected
                            ? context.getString(R.string.deselect_all)
                            : context.getString(R.string.select_all));

            Drawable drawableTop =
                    isAllSelected
                            ? context.getDrawable(R.drawable.ic_main_not_selected)
                            : context.getDrawable(R.drawable.ic_main_all_selected);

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
    public void deleteImage() {
        if (delList != null && !delList.isEmpty()) {
            // 移入回收站，代替直接删除
            try {
                int count = TrashManager.moveToTrash(context, delList);
                if (count > 0) {
                    baseFragment.showShortToast(
                            context.getString(R.string.moved_to_trash_count, count));
                } else {
                    baseFragment.showShortToast(
                            context.getString(R.string.move_to_trash_failed));
                }
            } catch (RecoverableSecurityException e) {
                // 需要系统授权删除：文件已移回原位，弹窗请求系统授权；
                // 授权结果回到 onActivityResult 后重试。
                baseFragment.requestConfirmDialog(e);
                return;
            }
            pictureListAdapter.notifyDataSetChanged();
            updateBottomBarBySelection();
        }
    }
}
