package com.fde.gallery3d.ui.favorite;

import android.os.Bundle;

import androidx.annotation.Nullable;

import com.fde.gallery3d.R;
import com.fde.gallery3d.ui.base.BaseMediaGridFragment;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.common.MediaRepository;

import java.util.List;

/**
 * 收藏页面。
 */
public class FavoriteFragment extends BaseMediaGridFragment {

    public FavoriteFragment() {
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 单击选中 + 底部操作栏；收藏页没有“收藏”按钮，只提供“取消收藏”
        selectionEnabled = true;
        gridMode = GridMode.FAVORITE;
    }

    @Override
    protected void loadMedia(List<Multimedia> out) {
        out.addAll(MediaRepository.loadFavorites(requireContext()));
    }

    @Override
    protected String getEmptyText() {
        return getString(R.string.empty_favorite);
    }

    @Override
    protected void onDataLoaded(List<Multimedia> data) {
        showHeader(!data.isEmpty(),
                getString(R.string.favorite_count, data.size()),
                null);
    }
}
