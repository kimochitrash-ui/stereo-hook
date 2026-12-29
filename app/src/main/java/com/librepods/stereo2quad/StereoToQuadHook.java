package com.librepods.stereo2quad;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Promotes stereo (2.0) USAGE_MEDIA / STREAM_MUSIC AudioTracks to 4.0 CHANNEL_OUT_QUAD
 * (FL = L, FR = R, BL = 0, BR = 0) so Android's head-tracked Spatializer engages.
 */
public class StereoToQuadHook implements IXposedHookLoadPackage {

    private static final String TAG = "Stereo2Quad";
    private static final String SELF_PACKAGE = "com.librepods.stereo2quad";

    private static final String EXTRA_PROMOTED_ENCODING = "s2q_promoted_encoding";
    private static final String EXTRA_WRITE_STATE = "s2q_write_state";

    private static final Map<AudioTrack, Integer> TRACK_ENCODINGS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final ThreadLocal<Boolean> IN_HOOK =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static final ThreadLocal<byte[]> SCRATCH_BYTES = new ThreadLocal<>();
    private static final ThreadLocal<byte[]> SCRATCH_SRC_BYTES = new ThreadLocal<>();
    private static final ThreadLocal<short[]> SCRATCH_SHORTS = new ThreadLocal<>();
    private static final ThreadLocal<float[]> SCRATCH_FLOATS = new ThreadLocal<>();
    private static final ThreadLocal<ByteBuffer> SCRATCH_DIRECT_BUF = new ThreadLocal<>();

    private static final class WriteState {
        final ByteBuffer originalBuffer;
        final int originalPosition;
        final int originalLimit;

        WriteState(ByteBuffer originalBuffer, int originalPosition, int originalLimit) {
            this.originalBuffer = originalBuffer;
            this.originalPosition = originalPosition;
            this.originalLimit = originalLimit;
        }
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.packageName == null || SELF_PACKAGE.equals(lpparam.packageName)) {
            return;
        }

        XposedBridge.log(TAG + ": hooking AudioTrack in " + lpparam.packageName);

        hookConstructors();
        hookWriteMethods();
    }

    private void hookConstructors() {
        XposedBridge.hookAllConstructors(AudioTrack.class, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(IN_HOOK.get())) {
                    return;
                }
                IN_HOOK.set(Boolean.TRUE);
                try {
                    Object[] args = param.args;
                    if (args == null) {
                        return;
                    }

                    // Modern constructor (used directly and by AudioTrack.Builder.build()):
                    // AudioTrack(AudioAttributes attributes, AudioFormat format,
                    //            int bufferSizeInBytes, int mode, int sessionId)
                    if (args.length == 5
                            && args[0] instanceof AudioAttributes
                            && args[1] instanceof AudioFormat
                            && args[2] instanceof Integer) {
                        AudioAttributes attrs = (AudioAttributes) args[0];
                        AudioFormat format = (AudioFormat) args[1];
                        int origBufferSize = (Integer) args[2];

                        if (attrs.getUsage() != AudioAttributes.USAGE_MEDIA) {
                            return;
                        }

                        int encoding = format.getEncoding();
                        if (!isSupportedEncoding(encoding)) {
                            return;
                        }

                        int channelMask = format.getChannelMask();
                        if (channelMask != AudioFormat.CHANNEL_OUT_STEREO) {
                            return;
                        }

                        int sampleRate = format.getSampleRate();
                        AudioFormat quadFormat = new AudioFormat.Builder()
                                .setEncoding(encoding)
                                .setSampleRate(sampleRate)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_QUAD)
                                .build();

                        int newBufferSize = computeQuadBufferSize(origBufferSize, sampleRate, encoding);
                        args[1] = quadFormat;
                        args[2] = newBufferSize;
                        param.setObjectExtra(EXTRA_PROMOTED_ENCODING, encoding);
                        return;
                    }

                    // Legacy constructors:
                    // AudioTrack(int streamType, int sampleRateInHz, int channelConfig,
                    //            int audioFormat, int bufferSizeInBytes, int mode [, int sessionId])
                    if ((args.length == 6 || args.length == 7)
                            && args[0] instanceof Integer
                            && args[1] instanceof Integer
                            && args[2] instanceof Integer
                            && args[3] instanceof Integer
                            && args[4] instanceof Integer) {
                        int streamType = (Integer) args[0];
                        int sampleRate = (Integer) args[1];
                        int channelConfig = (Integer) args[2];
                        int encoding = (Integer) args[3];
                        int origBufferSize = (Integer) args[4];

                        if (streamType != AudioManager.STREAM_MUSIC) {
                            return;
                        }
                        if (channelConfig != AudioFormat.CHANNEL_OUT_STEREO) {
                            return;
                        }
                        if (!isSupportedEncoding(encoding)) {
                            return;
                        }

                        int newBufferSize = computeQuadBufferSize(origBufferSize, sampleRate, encoding);
                        args[2] = AudioFormat.CHANNEL_OUT_QUAD;
                        args[4] = newBufferSize;
                        param.setObjectExtra(EXTRA_PROMOTED_ENCODING, encoding);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + ": constructor beforeHook error: " + t);
                } finally {
                    IN_HOOK.set(Boolean.FALSE);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable()) {
                    return;
                }
                Object encodingObj = param.getObjectExtra(EXTRA_PROMOTED_ENCODING);
                if (encodingObj instanceof Integer && param.thisObject instanceof AudioTrack) {
                    AudioTrack track = (AudioTrack) param.thisObject;
                    int encoding = (Integer) encodingObj;
                    TRACK_ENCODINGS.put(track, encoding);
                    XposedBridge.log(TAG + ": promoted AudioTrack " + System.identityHashCode(track)
                            + " encoding=" + encoding + " ch=" + track.getChannelCount()
                            + " sr=" + track.getSampleRate());
                }
            }
        });
    }

    private void hookWriteMethods() {
        XposedBridge.hookAllMethods(AudioTrack.class, "write", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (Boolean.TRUE.equals(IN_HOOK.get())) {
                    return;
                }
                if (!(param.thisObject instanceof AudioTrack) || param.args == null || param.args.length < 3) {
                    return;
                }

                AudioTrack track = (AudioTrack) param.thisObject;
                Integer encoding = TRACK_ENCODINGS.get(track);
                if (encoding == null) {
                    return;
                }

                IN_HOOK.set(Boolean.TRUE);
                try {
                    Object data = param.args[0];
                    if (data instanceof byte[]) {
                        handleByteArrayWrite(param, (byte[]) data, encoding);
                    } else if (data instanceof short[]) {
                        handleShortArrayWrite(param, (short[]) data);
                    } else if (data instanceof float[]) {
                        handleFloatArrayWrite(param, (float[]) data);
                    } else if (data instanceof ByteBuffer) {
                        handleByteBufferWrite(param, (ByteBuffer) data, encoding);
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + ": write beforeHook error: " + t);
                } finally {
                    IN_HOOK.set(Boolean.FALSE);
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object stateObj = param.getObjectExtra(EXTRA_WRITE_STATE);
                if (!(stateObj instanceof WriteState)) {
                    return;
                }

                Object resultObj = param.getResult();
                if (!(resultObj instanceof Integer)) {
                    return;
                }

                int written = (Integer) resultObj;
                if (written <= 0) {
                    return;
                }

                // Quad frame size is exactly 2x stereo frame size.
                int stereoWritten = written / 2;
                WriteState state = (WriteState) stateObj;
                if (state.originalBuffer != null) {
                    int maxAdvance = Math.max(0, state.originalLimit - state.originalPosition);
                    int newPos = state.originalPosition + Math.min(stereoWritten, maxAdvance);
                    state.originalBuffer.position(newPos);
                }
                param.setResult(stereoWritten);
            }
        });
    }

    private void handleByteArrayWrite(XC_MethodHook.MethodHookParam param, byte[] src, int encoding) {
        if (!(param.args[1] instanceof Integer) || !(param.args[2] instanceof Integer)) {
            return;
        }
        int offset = (Integer) param.args[1];
        int size = (Integer) param.args[2];
        if (size <= 0 || offset < 0 || offset > src.length - size) {
            return;
        }

        int stereoFrameBytes = bytesPerStereoFrame(encoding);
        int frames = size / stereoFrameBytes;
        if (frames <= 0) {
            return;
        }

        int quadBytes = frames * stereoFrameBytes * 2;
        byte[] dst = getScratchBytes(quadBytes);
        expandStereoToQuadBytes(src, offset, dst, 0, frames, stereoFrameBytes);

        param.args[0] = dst;
        param.args[1] = 0;
        param.args[2] = quadBytes;
        param.setObjectExtra(EXTRA_WRITE_STATE, new WriteState(null, 0, 0));
    }

    private void handleShortArrayWrite(XC_MethodHook.MethodHookParam param, short[] src) {
        if (!(param.args[1] instanceof Integer) || !(param.args[2] instanceof Integer)) {
            return;
        }
        int offset = (Integer) param.args[1];
        int size = (Integer) param.args[2];
        if (size <= 0 || offset < 0 || offset > src.length - size) {
            return;
        }

        int frames = size / 2;
        if (frames <= 0) {
            return;
        }

        int quadSamples = frames * 4;
        short[] dst = getScratchShorts(quadSamples);
        int si = offset;
        int di = 0;
        for (int i = 0; i < frames; i++) {
            dst[di++] = src[si++];
            dst[di++] = src[si++];
            dst[di++] = 0;
            dst[di++] = 0;
        }

        param.args[0] = dst;
        param.args[1] = 0;
        param.args[2] = quadSamples;
        param.setObjectExtra(EXTRA_WRITE_STATE, new WriteState(null, 0, 0));
    }

    private void handleFloatArrayWrite(XC_MethodHook.MethodHookParam param, float[] src) {
        if (!(param.args[1] instanceof Integer) || !(param.args[2] instanceof Integer)) {
            return;
        }
        int offset = (Integer) param.args[1];
        int size = (Integer) param.args[2];
        if (size <= 0 || offset < 0 || offset > src.length - size) {
            return;
        }

        int frames = size / 2;
        if (frames <= 0) {
            return;
        }

        int quadSamples = frames * 4;
        float[] dst = getScratchFloats(quadSamples);
        int si = offset;
        int di = 0;
        for (int i = 0; i < frames; i++) {
            dst[di++] = src[si++];
            dst[di++] = src[si++];
            dst[di++] = 0f;
            dst[di++] = 0f;
        }

        param.args[0] = dst;
        param.args[1] = 0;
        param.args[2] = quadSamples;
        param.setObjectExtra(EXTRA_WRITE_STATE, new WriteState(null, 0, 0));
    }

    private void handleByteBufferWrite(XC_MethodHook.MethodHookParam param, ByteBuffer src, int encoding) {
        if (!(param.args[1] instanceof Integer)) {
            return;
        }
        int requestedSize = (Integer) param.args[1];
        if (requestedSize <= 0) {
            return;
        }

        int origPos = src.position();
        int origLimit = src.limit();
        int available = Math.min(requestedSize, Math.max(0, origLimit - origPos));

        int stereoFrameBytes = bytesPerStereoFrame(encoding);
        int frames = available / stereoFrameBytes;
        if (frames <= 0) {
            return;
        }

        int stereoBytes = frames * stereoFrameBytes;
        int quadBytes = stereoBytes * 2;

        byte[] quadArray = getScratchBytes(quadBytes);
        if (src.hasArray()) {
            expandStereoToQuadBytes(
                    src.array(),
                    src.arrayOffset() + origPos,
                    quadArray,
                    0,
                    frames,
                    stereoFrameBytes
            );
        } else {
            byte[] srcCopy = getScratchSrcBytes(stereoBytes);
            ByteBuffer dup = src.duplicate();
            dup.position(origPos);
            dup.get(srcCopy, 0, stereoBytes);
            expandStereoToQuadBytes(srcCopy, 0, quadArray, 0, frames, stereoFrameBytes);
        }

        ByteBuffer directDst = getScratchDirectBuffer(quadBytes, src.order());
        directDst.clear();
        directDst.put(quadArray, 0, quadBytes);
        directDst.flip();

        param.args[0] = directDst;
        param.args[1] = quadBytes;
        param.setObjectExtra(EXTRA_WRITE_STATE, new WriteState(src, origPos, origLimit));
    }

    private static void expandStereoToQuadBytes(
            byte[] src,
            int srcOffset,
            byte[] dst,
            int dstOffset,
            int frames,
            int stereoFrameBytes
    ) {
        int si = srcOffset;
        int di = dstOffset;
        if (stereoFrameBytes == 4) {
            // ENCODING_PCM_16BIT: 2 bytes L + 2 bytes R -> L, R, 0, 0
            for (int i = 0; i < frames; i++) {
                dst[di++] = src[si++];
                dst[di++] = src[si++];
                dst[di++] = src[si++];
                dst[di++] = src[si++];
                dst[di++] = 0;
                dst[di++] = 0;
                dst[di++] = 0;
                dst[di++] = 0;
            }
        } else {
            // ENCODING_PCM_FLOAT: 4 bytes L + 4 bytes R -> L, R, 0f, 0f
            for (int i = 0; i < frames; i++) {
                System.arraycopy(src, si, dst, di, 8);
                si += 8;
                di += 8;
                Arrays.fill(dst, di, di + 8, (byte) 0);
                di += 8;
            }
        }
    }

    private static boolean isSupportedEncoding(int encoding) {
        return encoding == AudioFormat.ENCODING_PCM_16BIT
                || encoding == AudioFormat.ENCODING_PCM_FLOAT;
    }

    private static int bytesPerStereoFrame(int encoding) {
        return encoding == AudioFormat.ENCODING_PCM_FLOAT ? 8 : 4;
    }

    private static int computeQuadBufferSize(int origBufferSize, int sampleRate, int encoding) {
        int quadFrameBytes = bytesPerStereoFrame(encoding) * 2;
        int doubled = Math.max(origBufferSize * 2, quadFrameBytes);
        int minQuad = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_QUAD, encoding);
        int target = (minQuad > 0) ? Math.max(doubled, minQuad) : doubled;
        int remainder = target % quadFrameBytes;
        return remainder == 0 ? target : target + (quadFrameBytes - remainder);
    }

    private static byte[] getScratchBytes(int minLength) {
        byte[] buf = SCRATCH_BYTES.get();
        if (buf == null || buf.length < minLength) {
            buf = new byte[minLength];
            SCRATCH_BYTES.set(buf);
        }
        return buf;
    }

    private static byte[] getScratchSrcBytes(int minLength) {
        byte[] buf = SCRATCH_SRC_BYTES.get();
        if (buf == null || buf.length < minLength) {
            buf = new byte[minLength];
            SCRATCH_SRC_BYTES.set(buf);
        }
        return buf;
    }

    private static short[] getScratchShorts(int minLength) {
        short[] buf = SCRATCH_SHORTS.get();
        if (buf == null || buf.length < minLength) {
            buf = new short[minLength];
            SCRATCH_SHORTS.set(buf);
        }
        return buf;
    }

    private static float[] getScratchFloats(int minLength) {
        float[] buf = SCRATCH_FLOATS.get();
        if (buf == null || buf.length < minLength) {
            buf = new float[minLength];
            SCRATCH_FLOATS.set(buf);
        }
        return buf;
    }

    private static ByteBuffer getScratchDirectBuffer(int minCapacity, ByteOrder order) {
        ByteBuffer buf = SCRATCH_DIRECT_BUF.get();
        if (buf == null || buf.capacity() < minCapacity) {
            buf = ByteBuffer.allocateDirect(minCapacity);
            SCRATCH_DIRECT_BUF.set(buf);
        }
        buf.order(order);
        return buf;
    }
}
