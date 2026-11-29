package com.hamsa.chat;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Makes a smaller copy of a video for a story, with the phone's own (hardware) video encoder:
 * decode → draw each frame at the new size (OpenGL) → encode as H.264 → MP4. The sound is copied as it is.
 * Only the first maxUs microseconds are kept (stories are at most 2 minutes).
 */
final class StoryVideo {
    interface Progress { void on(float f); }

    private StoryVideo() { }

    /** Returns {width, height, durationMs} of the new video as it is shown (after rotation). */
    static int[] make(Context c, Uri src, File out, int shortSide, int bitrate, long maxUs, Progress prog) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null, enc = null;
        InputSurface in = null;
        OutputSurface os = null;
        MediaMuxer mux = null;
        boolean muxStarted = false;
        HandlerThread frames = new HandlerThread("story-frames");
        frames.start();
        try {
            ex.setDataSource(c, src, null);
            int vi = -1, ai = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (m == null) continue;
                if (vi < 0 && m.startsWith("video/")) vi = i;
                else if (ai < 0 && m.equals("audio/mp4a-latm")) ai = i;          // AAC sound can be copied as it is
            }
            if (vi < 0) throw new Exception("no video");
            MediaFormat vf = ex.getTrackFormat(vi);
            int w = vf.getInteger(MediaFormat.KEY_WIDTH), h = vf.getInteger(MediaFormat.KEY_HEIGHT);
            int rot = 0;
            long durUs = vf.containsKey(MediaFormat.KEY_DURATION) ? vf.getLong(MediaFormat.KEY_DURATION) : 0;
            MediaMetadataRetriever mr = new MediaMetadataRetriever();
            try {
                mr.setDataSource(c, src);
                String r = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if (r != null) rot = Integer.parseInt(r);
                if (durUs <= 0) { String d = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION); if (d != null) durUs = Long.parseLong(d) * 1000; }
            } catch (Exception ignored) {
            } finally {
                try { mr.release(); } catch (Exception ignored) { }
            }
            if (vf.containsKey("rotation-degrees")) rot = vf.getInteger("rotation-degrees");
            long endUs = durUs > 0 ? Math.min(durUs, maxUs) : maxUs;

            float k = Math.min(1f, shortSide / (float) Math.min(w, h));
            int ow = Math.max(16, Math.round(w * k / 2f) * 2), oh = Math.max(16, Math.round(h * k / 2f) * 2);

            MediaFormat ef = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ow, oh);
            ef.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            ef.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            try {
                enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception e) {                      // some encoders only take sizes in steps of 16
                ow = Math.max(16, (ow + 8) / 16 * 16); oh = Math.max(16, (oh + 8) / 16 * 16);
                ef.setInteger(MediaFormat.KEY_WIDTH, ow); ef.setInteger(MediaFormat.KEY_HEIGHT, oh);
                enc.reset();
                enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            in = new InputSurface(enc.createInputSurface());
            in.makeCurrent();
            enc.start();
            os = new OutputSurface(new Handler(frames.getLooper()));

            String vmime = vf.getString(MediaFormat.KEY_MIME);
            dec = MediaCodec.createDecoderByType(vmime);
            vf.setInteger("rotation-degrees", 0);          // draw the frames as stored; the file keeps the rotation as a hint
            dec.configure(vf, os.surface, null, 0);
            dec.start();
            ex.selectTrack(vi);

            mux = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rot != 0) mux.setOrientationHint(rot);
            MediaFormat af = ai >= 0 ? ex.getTrackFormat(ai) : null;
            int muxV = -1, muxA = -1;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inDone = false, decDone = false, encDone = false;
            long lastProg = 0;
            while (!encDone) {
                if (!inDone) {
                    int ii = dec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int n = b == null ? -1 : ex.readSampleData(b, 0);
                        long t = ex.getSampleTime();
                        if (n < 0 || t > endUs) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, n, t, 0);
                            ex.advance();
                        }
                    }
                }
                boolean more = true;
                while (more) {                            // everything the encoder has ready goes into the file
                    int oi = enc.dequeueOutputBuffer(info, decDone ? 10000 : 0);
                    if (oi == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        more = false;
                    } else if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        muxV = mux.addTrack(enc.getOutputFormat());
                        if (af != null) muxA = mux.addTrack(af);
                        mux.start();
                        muxStarted = true;
                    } else if (oi >= 0) {
                        ByteBuffer ob = enc.getOutputBuffer(oi);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                        if (info.size > 0 && muxStarted && ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            mux.writeSampleData(muxV, ob, info);
                            long now = System.currentTimeMillis();
                            if (prog != null && now - lastProg > 300) { lastProg = now; prog.on(Math.min(0.99f, info.presentationTimeUs / (float) Math.max(1, endUs))); }
                        }
                        enc.releaseOutputBuffer(oi, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) { encDone = true; more = false; }
                    }
                }
                if (!decDone) {
                    int di = dec.dequeueOutputBuffer(info, 10000);
                    if (di >= 0) {
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        boolean draw = info.size != 0 && info.presentationTimeUs <= endUs;
                        long pts = info.presentationTimeUs;
                        dec.releaseOutputBuffer(di, draw);
                        if (draw) {
                            os.awaitNewImage();
                            os.drawImage(ow, oh);
                            in.setPresentationTime(pts * 1000);
                            in.swapBuffers();
                        }
                        if (eos) { enc.signalEndOfInputStream(); decDone = true; }
                    }
                }
            }
            if (!muxStarted) throw new Exception("no frames");
            if (af != null && muxA >= 0) {                // the sound, copied without re-encoding
                MediaExtractor ax = new MediaExtractor();
                try {
                    ax.setDataSource(c, src, null);
                    ax.selectTrack(ai);
                    int cap = af.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) ? af.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : 1 << 20;
                    ByteBuffer buf = ByteBuffer.allocate(Math.max(cap, 64 * 1024));
                    MediaCodec.BufferInfo ainfo = new MediaCodec.BufferInfo();
                    while (true) {
                        buf.clear();
                        int n = ax.readSampleData(buf, 0);
                        long t = ax.getSampleTime();
                        if (n < 0 || t > endUs) break;
                        int fl = (ax.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                        ainfo.set(0, n, t, fl);
                        mux.writeSampleData(muxA, buf, ainfo);
                        ax.advance();
                    }
                } finally {
                    ax.release();
                }
            }
            int dw = (rot == 90 || rot == 270) ? oh : ow, dh = (rot == 90 || rot == 270) ? ow : oh;
            return new int[]{dw, dh, (int) (endUs / 1000)};
        } finally {
            try { if (dec != null) { dec.stop(); dec.release(); } } catch (Exception ignored) { }
            try { if (enc != null) { enc.stop(); enc.release(); } } catch (Exception ignored) { }
            try { if (os != null) os.release(); } catch (Exception ignored) { }
            try { if (in != null) in.release(); } catch (Exception ignored) { }
            try { if (mux != null) { if (muxStarted) mux.stop(); mux.release(); } } catch (Exception ignored) { }
            try { ex.release(); } catch (Exception ignored) { }
            frames.quitSafely();
        }
    }

    /** The encoder's input, as an OpenGL drawing surface. */
    private static final class InputSurface {
        private static final int EGL_RECORDABLE_ANDROID = 0x3142;
        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface eglSurface = EGL14.EGL_NO_SURFACE;
        private Surface surface;

        InputSurface(Surface s) {
            surface = s;
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw new RuntimeException("egl init");
            int[] attr = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE};
            EGLConfig[] cfg = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(display, attr, 0, cfg, 0, 1, num, 0) || num[0] < 1) throw new RuntimeException("egl config");
            int[] ctx = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, cfg[0], EGL14.EGL_NO_CONTEXT, ctx, 0);
            if (context == null || context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("egl context");
            int[] sa = {EGL14.EGL_NONE};
            eglSurface = EGL14.eglCreateWindowSurface(display, cfg[0], surface, sa, 0);
            if (eglSurface == null || eglSurface == EGL14.EGL_NO_SURFACE) throw new RuntimeException("egl surface");
        }

        void makeCurrent() { if (!EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) throw new RuntimeException("egl current"); }
        void swapBuffers() { EGL14.eglSwapBuffers(display, eglSurface); }
        void setPresentationTime(long ns) { EGLExt.eglPresentationTimeANDROID(display, eglSurface, ns); }

        void release() {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                EGL14.eglDestroySurface(display, eglSurface);
                EGL14.eglDestroyContext(display, context);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(display);
            }
            if (surface != null) surface.release();
            display = EGL14.EGL_NO_DISPLAY; context = EGL14.EGL_NO_CONTEXT; eglSurface = EGL14.EGL_NO_SURFACE; surface = null;
        }
    }

    /** The decoder's output: frames arrive in an OpenGL texture and are drawn, scaled, onto the encoder's surface. */
    private static final class OutputSurface implements SurfaceTexture.OnFrameAvailableListener {
        private static final String VS = "uniform mat4 uMVP;\nuniform mat4 uST;\nattribute vec4 aPos;\nattribute vec4 aTex;\nvarying vec2 vTex;\n"
                + "void main() {\n  gl_Position = uMVP * aPos;\n  vTex = (uST * aTex).xy;\n}\n";
        private static final String FS = "#extension GL_OES_EGL_image_external : require\nprecision mediump float;\nvarying vec2 vTex;\n"
                + "uniform samplerExternalOES sTex;\nvoid main() {\n  gl_FragColor = texture2D(sTex, vTex);\n}\n";
        private static final float[] QUAD = {-1, -1, 0, 0, 0, 1, -1, 0, 1, 0, -1, 1, 0, 0, 1, 1, 1, 0, 1, 1};
        final Surface surface;
        private final SurfaceTexture tex;
        private final Object lock = new Object();
        private boolean ready;
        private final int prog, texId, uMVP, uST, aPos, aTex;
        private final FloatBuffer quad;
        private final float[] mvp = new float[16], st = new float[16];

        OutputSurface(Handler h) {
            quad = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            quad.put(QUAD).position(0);
            prog = program(VS, FS);
            aPos = GLES20.glGetAttribLocation(prog, "aPos");
            aTex = GLES20.glGetAttribLocation(prog, "aTex");
            uMVP = GLES20.glGetUniformLocation(prog, "uMVP");
            uST = GLES20.glGetUniformLocation(prog, "uST");
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            texId = t[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            tex = new SurfaceTexture(texId);
            tex.setOnFrameAvailableListener(this, h);
            surface = new Surface(tex);
            Matrix.setIdentityM(mvp, 0);
        }

        private static int shader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) { GLES20.glDeleteShader(s); throw new RuntimeException("shader"); }
            return s;
        }

        private static int program(String vs, String fs) {
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs));
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs));
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) { GLES20.glDeleteProgram(p); throw new RuntimeException("program"); }
            return p;
        }

        @Override
        public void onFrameAvailable(SurfaceTexture st) {
            synchronized (lock) { ready = true; lock.notifyAll(); }
        }

        void awaitNewImage() throws InterruptedException {
            synchronized (lock) {
                long until = System.currentTimeMillis() + 3000;
                while (!ready) {
                    long left = until - System.currentTimeMillis();
                    if (left <= 0) throw new RuntimeException("frame timeout");
                    lock.wait(left);
                }
                ready = false;
            }
            tex.updateTexImage();
        }

        void drawImage(int w, int h) {
            tex.getTransformMatrix(st);
            GLES20.glViewport(0, 0, w, h);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(prog);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            quad.position(0);
            GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 20, quad);
            GLES20.glEnableVertexAttribArray(aPos);
            quad.position(3);
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 20, quad);
            GLES20.glEnableVertexAttribArray(aTex);
            GLES20.glUniformMatrix4fv(uMVP, 1, false, mvp, 0);
            GLES20.glUniformMatrix4fv(uST, 1, false, st, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glFinish();
        }

        void release() {
            surface.release();
            tex.release();
            GLES20.glDeleteProgram(prog);
            GLES20.glDeleteTextures(1, new int[]{texId}, 0);
        }
    }
}
