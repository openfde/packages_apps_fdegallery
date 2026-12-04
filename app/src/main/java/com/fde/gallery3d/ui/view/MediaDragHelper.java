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
package com.fde.gallery3d.ui.view;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.RectF;
import android.net.Uri;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;

import com.fde.gallery3d.ui.bean.Multimedia;
import com.fde.gallery3d.ui.common.Constant;
import com.fde.gallery3d.ui.utils.DeviceUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 媒体拖拽工具：在列表里长按条目后，把选中的图片 / 视频用系统拖拽的方式拖出窗口，
 * 可以直接拖到微信 / QQ / 桌面等目标发送，行为与 DocumentsUI（文件管理器）的文件拖拽一致。
 * <p>
 * 实现要点：
 * <ul>
 *   <li>通过 {@link View#startDragAndDrop} 以 {@link View#DRAG_FLAG_GLOBAL} 启动跨窗口拖拽；</li>
 *   <li>ClipData 里携带 FileProvider 的 content URI，并用 ContentResolver 解析出每个文件的
 *       真实 MIME 类型填入 ClipDescription，让接收方（微信 / QQ）按类型识别文件；</li>
 *   <li>配合 {@link View#DRAG_FLAG_GLOBAL_URI_READ}，拖拽期间接收方获得读取这些文件的权限；</li>
 *   <li>拖拽阴影画出被拖条目的缩略图，多条时右上角叠加数量角标。</li>
 * </ul>
 */
public final class MediaDragHelper {

    private MediaDragHelper() {
    }

    /**
     * 计算本次拖拽携带的媒体列表：被长按的条目已选中时拖动全部选中项；
     * 未选中时只拖动被长按的这一个（与 DocumentsUI 的选中拖拽语义一致）。
     */
    @NonNull
    public static List<Multimedia> resolveDragItems(List<Multimedia> all, int pressedPosition) {
        List<Multimedia> result = new ArrayList<>();
        if (all == null || all.isEmpty()
                || pressedPosition < 0 || pressedPosition >= all.size()) {
            return result;
        }
        Multimedia pressed = all.get(pressedPosition);
        if (pressed != null && pressed.isSelected()) {
            for (Multimedia media : all) {
                if (media != null && media.isSelected()) {
                    result.add(media);
                }
            }
        } else if (pressed != null) {
            result.add(pressed);
        }
        return result;
    }

    /**
     * 以 Android 全局拖拽启动对 medias 的拖出操作。调用时机：条目长按
     * （GestureDetector 的 onLongPress）。调用异常（例如视图尚未附加到窗口）会被吞掉，不崩溃。
     */
    public static void startDrag(View anchor, Context context, List<Multimedia> medias) {
        if (anchor == null || context == null || medias == null || medias.isEmpty()) {
            return;
        }
        ArrayList<Uri> uris = new ArrayList<>();
        // 用 ContentResolver 按 URI 解析每个文件的真实 MIME（image/jpeg、video/mp4 等），
        // 与 DocumentsUI 的做法一致；解析不到的再按类型给出通配兜底。
        Set<String> mimeTypes = new LinkedHashSet<>();
        boolean hasImage = false;
        boolean hasVideo = false;
        for (Multimedia media : medias) {
            if (media == null || media.getPath() == null) {
                continue;
            }
            Uri uri;
            try {
                uri = FileProvider.getUriForFile(
                        context,
                        Constant.getProviderAuthority(context),
                        new File(media.getPath()));
            } catch (Exception e) {
                // 文件不在 FileProvider 声明的路径下（异常情况），跳过这一条
                continue;
            }
            uris.add(uri);
            String resolved = context.getContentResolver().getType(uri);
            if (resolved == null) {
                if (media.getMediaType() == Constant.MEDIA_VIDEO) {
                    resolved = "video/*";
                    hasVideo = true;
                } else {
                    resolved = "image/*";
                    hasImage = true;
                }
            } else if (resolved.startsWith("video/")) {
                hasVideo = true;
            } else {
                hasImage = true;
            }
            mimeTypes.add(resolved);
        }
        if (uris.isEmpty() || mimeTypes.isEmpty()) {
            return;
        }

        ClipData clipData;
        if (uris.size() == 1) {
            // 单条：直接由 ContentResolver 解析出真实 MIME，兼容性最好
            clipData = ClipData.newUri(context.getContentResolver(), "gallery", uris.get(0));
        } else {
            // 多条：ClipDescription 带上解析出的所有 MIME；若系统没能解析任何类型，退化为通配
            if (mimeTypes.isEmpty()) {
                if (hasVideo && hasImage) {
                    mimeTypes.add("*/*");
                } else if (hasVideo) {
                    mimeTypes.add("video/*");
                } else {
                    mimeTypes.add("image/*");
                }
            }
            ClipData.Item first = new ClipData.Item(uris.get(0));
            clipData = new ClipData(
                    new ClipDescription("gallery", mimeTypes.toArray(new String[0])), first);
            for (int i = 1; i < uris.size(); i++) {
                clipData.addItem(new ClipData.Item(uris.get(i)));
            }
        }

        MediaDragShadow shadow = new MediaDragShadow(anchor, context, uris.size());
        int flags = View.DRAG_FLAG_GLOBAL | View.DRAG_FLAG_GLOBAL_URI_READ
                | View.DRAG_FLAG_OPAQUE;
        try {
            anchor.startDragAndDrop(clipData, shadow, null, flags);
        } catch (Exception e) {
            // 拖拽启动失败（例如已有一次拖拽在进行）：不影响列表其它交互
            e.printStackTrace();
        }
    }

    /**
     * 简单拖拽阴影：画出被拖条目的缩略图，多条时在右上角叠加数量角标。
     */
    private static final class MediaDragShadow extends View.DragShadowBuilder {

        private final Bitmap thumb;
        private final int count;
        private final int width;
        private final int height;
        private final int badgeSize;
        private final Paint badgePaint;
        private final Paint borderPaint;
        private final float radius;

        MediaDragShadow(View anchor, Context context, int count) {
            this.count = count;

            int sourceW = anchor.getWidth();
            int sourceH = anchor.getHeight();
            if (sourceW <= 0) {
                sourceW = Math.max(1, DeviceUtils.dpToPx(context, 120));
            }
            if (sourceH <= 0) {
                sourceH = (int) (sourceW * 0.8f);
            }
            Bitmap captured = null;
            try {
                captured = Bitmap.createBitmap(sourceW, sourceH, Bitmap.Config.ARGB_8888);
                anchor.draw(new Canvas(captured));
            } catch (Exception e) {
                // 绘制失败时阴影只显示纯色底板 + 角标
                captured = null;
            }
            this.thumb = captured;

            // 拖拽阴影尺寸：单条最大 96dp，多条缩到 72dp 并加角标
            int maxDp = count > 1 ? 72 : 96;
            float scale = Math.min((float) DeviceUtils.dpToPx(context, maxDp) / sourceW, 1f);
            this.width = Math.max(1, (int) (sourceW * scale));
            this.height = Math.max(1, (int) (sourceH * scale));
            this.badgeSize = Math.max(1, DeviceUtils.dpToPx(context, 18));
            this.radius = DeviceUtils.dpToPx(context, 4);
            this.badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            this.badgePaint.setColor(Color.parseColor("#FF3B30"));
            this.borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            this.borderPaint.setStyle(Paint.Style.STROKE);
            this.borderPaint.setStrokeWidth(Math.max(1, DeviceUtils.dpToPx(context, 1)));
            this.borderPaint.setColor(Color.parseColor("#66000000"));
        }

        @Override
        public void onProvideShadowMetrics(@NonNull Point shadowSize,
                                           @NonNull Point shadowTouchPoint) {
            shadowSize.set(width, height);
            shadowTouchPoint.set(width / 2, height / 2);
        }

        @Override
        public void onDrawShadow(@NonNull Canvas canvas) {
            RectF rect = new RectF(0, 0, width, height);
            if (thumb != null && !thumb.isRecycled()) {
                canvas.drawBitmap(thumb, null, rect, null);
            } else {
                canvas.drawColor(Color.rgb(235, 235, 235));
            }
            canvas.drawRoundRect(rect, radius, radius, borderPaint);

            if (count > 1) {
                float cx = width - badgeSize / 2f;
                float cy = badgeSize / 2f;
                float r = badgeSize / 2f;
                canvas.drawCircle(cx, cy, r, badgePaint);
                Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
                textPaint.setColor(Color.WHITE);
                textPaint.setTextSize(badgeSize * 0.55f);
                textPaint.setTextAlign(Paint.Align.CENTER);
                String text = String.valueOf(count);
                canvas.drawText(text, cx,
                        cy - (textPaint.ascent() + textPaint.descent()) / 2f, textPaint);
            }
        }
    }
}
