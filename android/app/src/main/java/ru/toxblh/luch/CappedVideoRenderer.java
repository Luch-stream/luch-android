// SPDX-License-Identifier: GPL-3.0-or-later
package ru.toxblh.luch;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil;
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer;

/**
 * The player's video renderer, which also holds a format to this TV's criteria ({@link PlayCaps}): one the player's
 * own check passes but that the criteria do not (measured rates below the declared ones, or a size and rate that
 * dropped too many frames here before) counts as beyond the decoders. The track selector then takes another
 * rendition of an HLS or DASH stream, or this one only when there is nothing else (and the player still tries every
 * decoder for it, software ones too). The decoder the criteria picked is tried first.
 */
@OptIn(markerClass = UnstableApi.class)
final class CappedVideoRenderer extends MediaCodecVideoRenderer {
    private final PlayCaps caps;

    CappedVideoRenderer(MediaCodecVideoRenderer.Builder builder, PlayCaps caps) {
        super(builder);
        this.caps = caps;
    }

    @Override
    protected int supportsFormat(MediaCodecSelector selector, Format format) throws MediaCodecUtil.DecoderQueryException {
        int s = super.supportsFormat(selector, format);
        if (RendererCapabilities.getFormatSupport(s) != C.FORMAT_HANDLED) return s;
        PlayCaps.Level level = caps.fit(format.sampleMimeType, format.width, format.height, format.frameRate).level;
        if (level != PlayCaps.Level.LOWERED && level != PlayCaps.Level.NO) return s;
        return (s & ~RendererCapabilities.FORMAT_SUPPORT_MASK) | C.FORMAT_EXCEEDS_CAPABILITIES;
    }

    /** The decoder the criteria picked goes first (PlayCaps.order): a lowered hardware one is not tried first. */
    @Override
    protected java.util.List<MediaCodecInfo> getDecoderInfos(MediaCodecSelector selector, Format format,
            boolean requiresSecureDecoder) throws MediaCodecUtil.DecoderQueryException {
        return ordered(caps, format, super.getDecoderInfos(selector, format, requiresSecureDecoder), i -> i.name);
    }

    /** A decoder's name. */
    interface Named<T> {
        String name(T t);
    }

    /** {@code infos} in the criteria's order for {@code format}. */
    static <T> java.util.List<T> ordered(PlayCaps caps, Format format, java.util.List<T> infos, Named<T> named) {
        java.util.List<String> names = new java.util.ArrayList<>(infos.size());
        for (T i : infos) names.add(named.name(i));
        java.util.List<T> out = new java.util.ArrayList<>(infos.size());
        for (int i : caps.order(format.sampleMimeType, format.width, format.height, format.frameRate, names)) {
            out.add(infos.get(i));
        }
        return out;
    }
}
