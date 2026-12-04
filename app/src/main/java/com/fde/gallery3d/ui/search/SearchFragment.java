package com.fde.gallery3d.ui.search;

import android.os.Bundle;
import android.text.TextUtils;

import androidx.annotation.Nullable;

import com.fde.gallery3d.R;
import com.fde.gallery3d.ui.base.BaseMediaGridFragment;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.common.MediaRepository;

import java.util.List;

/**
 * 搜索结果页面，数据来自左侧搜索框。
 */
public class SearchFragment extends BaseMediaGridFragment implements SearchState.Listener {

    private String query = "";
    private List<Multimedia> allMedia;

    public SearchFragment() {
    }

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        query = SearchState.getInstance().getQuery();
    }

    @Override
    public void onResume() {
        allMedia = null;
        SearchState.getInstance().register(this);
        super.onResume();
    }

    @Override
    public void onPause() {
        super.onPause();
        SearchState.getInstance().unregister(this);
    }

    @Override
    public void onSearchQueryChanged(String query) {
        this.query = query;
        reload();
    }

    @Override
    protected void loadMedia(List<Multimedia> out) {
        if (allMedia == null) {
            allMedia = MediaRepository.loadAll(requireContext());
        }
        if (TextUtils.isEmpty(query)) {
            return;
        }
        out.addAll(MediaRepository.filter(allMedia, query));
    }

    @Override
    protected String getEmptyText() {
        return getString(R.string.search_empty);
    }
}
