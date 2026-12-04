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
package com.fde.gallery3d.ui.utils;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;

import androidx.core.content.FileProvider;

import com.fde.gallery3d.R;
import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.common.Constant;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 媒体分享工具：把选中的图片 / 视频直接发送给微信、QQ 等系统分享目标。
 * <p>
 * 选一张或多张后用系统分享面板“发送给朋友”，接收方（微信 / QQ / 钉钉等）能否接收，
 * 取决于意图的 MIME 类型是否与接收方声明的过滤类型匹配，所以这里做了统一处理：
 * <ul>
 *   <li>全部图片采用图片 MIME（image 类型通配）；</li>
 *   <li>全部视频采用视频 MIME（video 类型通配）；</li>
 *   <li>图片与视频混合时采用任意文件 MIME，否则微信 / QQ 的视频过滤类型不会匹配图片类型；</li>
 *   <li>只选一张走 {@link Intent#ACTION_SEND}、多张走 {@link Intent#ACTION_SEND_MULTIPLE}，
 *       兼容更多接收方；</li>
 *   <li>通过 FileProvider 提供 content URI 并授予读取权限。</li>
 * </ul>
 */
public final class ShareUtils {

    private ShareUtils() {
    }

    /** 微信 / QQ 等单次可接收的最大条数（与系统相册一致，最多 9 条）。 */
    public static final int MAX_SHARE_COUNT = 9;

    /**
     * 构造已包好系统分享面板（微信 / QQ 等）的 Intent。
     *
     * @return 没有可分享的选中项时返回 null，由调用方提示；选中项超过 {@link #MAX_SHARE_COUNT}
     *         时调用方应当先做条数限制提示，本方法不限制条数。
     */
    public static Intent createShareIntent(Context context, List<Multimedia> selected) {
        if (context == null || selected == null) {
            return null;
        }
        ArrayList<Uri> uris = new ArrayList<>();
        boolean hasImage = false;
        boolean hasVideo = false;
        for (Multimedia media : selected) {
            if (media == null || media.getPath() == null) {
                continue;
            }
            uris.add(FileProvider.getUriForFile(
                    context,
                    Constant.getProviderAuthority(context),
                    new File(media.getPath())));
            if (media.getMediaType() == Constant.MEDIA_VIDEO) {
                hasVideo = true;
            } else {
                hasImage = true;
            }
        }
        if (uris.isEmpty()) {
            return null;
        }

        Intent intent = new Intent();
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (uris.size() == 1) {
            // 单条用 ACTION_SEND：接收方（例如微信“发送给朋友”）兼容性最好
            intent.setAction(Intent.ACTION_SEND);
            intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        } else {
            intent.setAction(Intent.ACTION_SEND_MULTIPLE);
            intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        }
        if (hasVideo && hasImage) {
            // 混合内容：声明 */*，让同时接收图片与视频的目标（微信 / QQ）能匹配
            intent.setType("*/*");
        } else if (hasVideo) {
            intent.setType("video/*");
        } else {
            intent.setType("image/*");
        }
        return Intent.createChooser(intent, context.getString(R.string.share));
    }
}
