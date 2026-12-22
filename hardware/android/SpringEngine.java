package dev.syzweft.signingtest;

import android.animation.ValueAnimator;
import android.os.Build;
import android.view.Choreographer;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import java.lang.ref.WeakReference;

/** Pure-SDK Choreographer-driven interruptible Hooke's-law spring physics and contextual haptics. */
final class SpringEngine {
    static final class SpringConfig {
        final float stiffness;
        final float dampingRatio;

        SpringConfig(float stiffness, float dampingRatio) {
            this.stiffness = stiffness;
            this.dampingRatio = dampingRatio;
        }
    }

    static final SpringConfig SNAPPY = new SpringConfig(560f, 0.96f);
    static final SpringConfig SMOOTH = new SpringConfig(380f, 0.94f);
    static final SpringConfig GENTLE = new SpringConfig(280f, 0.98f);

    static final float DEFAULT_PRESS_SCALE = 0.97f;
    private static final float SCALE_POS_THRESHOLD = 0.002f;
    private static final float SCALE_VEL_THRESHOLD = 0.025f;
    private static final float TRANSLATE_POS_THRESHOLD = 1.5f;
    private static final float TRANSLATE_VEL_THRESHOLD = 25f;

    interface FloatListener {
        void onUpdate(float value);
    }

    interface ViewUpdate {
        void apply(View view, float value);
    }

    private static final class WeakViewListener implements FloatListener {
        private final WeakReference<View> viewRef;
        private final ViewUpdate update;

        WeakViewListener(View view, ViewUpdate update) {
            this.viewRef = new WeakReference<>(view);
            this.update = update;
        }

        boolean isAlive() {
            return viewRef.get() != null;
        }

        @Override public void onUpdate(float value) {
            View target = viewRef.get();
            if (target != null) update.apply(target, value);
        }
    }

    static final class Spring implements Choreographer.FrameCallback {
        private SpringConfig config;
        private final FloatListener onUpdate;
        private Runnable onEnd;
        private float value;
        private float target;
        private float velocity;
        private float settleThreshold = SCALE_POS_THRESHOLD;
        private float velocityThreshold = SCALE_VEL_THRESHOLD;
        private long lastFrameNanos;
        private boolean running;

        Spring(float initial, SpringConfig config, FloatListener onUpdate) {
            this.value = initial;
            this.target = initial;
            this.config = config != null ? config : SMOOTH;
            this.onUpdate = onUpdate;
        }

        Spring setConfig(SpringConfig config) {
            if (config != null) this.config = config;
            return this;
        }

        Spring setThresholds(float positionThreshold, float velocityThreshold) {
            this.settleThreshold = positionThreshold;
            this.velocityThreshold = velocityThreshold;
            return this;
        }

        Spring setOnEnd(Runnable onEnd) {
            this.onEnd = onEnd;
            return this;
        }

        void setVelocity(float velocity) {
            this.velocity = velocity;
        }

        float getValue() {
            return value;
        }

        boolean isRunning() {
            return running;
        }

        void syncFromExternal(float current) {
            this.value = current;
            this.target = current;
            this.velocity = 0f;
            this.lastFrameNanos = 0L;
        }

        void snapTo(float targetValue) {
            cancel();
            if (onUpdate instanceof WeakViewListener && !((WeakViewListener) onUpdate).isAlive()) {
                this.onEnd = null;
                return;
            }
            this.value = targetValue;
            this.target = targetValue;
            this.velocity = 0f;
            if (onUpdate != null) onUpdate.onUpdate(value);
            Runnable end = this.onEnd;
            this.onEnd = null;
            if (end != null) end.run();
        }

        void animateTo(float targetValue) {
            this.target = targetValue;
            if (!ValueAnimator.areAnimatorsEnabled()) {
                snapTo(targetValue);
                return;
            }
            if (Math.abs(target - value) <= settleThreshold && Math.abs(velocity) <= velocityThreshold) {
                snapTo(targetValue);
                return;
            }
            if (!running) {
                running = true;
                lastFrameNanos = 0L;
                Choreographer.getInstance().postFrameCallback(this);
            }
        }

        void cancel() {
            if (running) {
                running = false;
                Choreographer.getInstance().removeFrameCallback(this);
            }
            lastFrameNanos = 0L;
        }

        @Override public void doFrame(long frameTimeNanos) {
            if (!running) return;
            if (onUpdate instanceof WeakViewListener && !((WeakViewListener) onUpdate).isAlive()) {
                cancel();
                this.onEnd = null;
                return;
            }
            if (!ValueAnimator.areAnimatorsEnabled()) {
                snapTo(target);
                return;
            }
            if (lastFrameNanos == 0L) {
                lastFrameNanos = frameTimeNanos;
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            float dt = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f;
            lastFrameNanos = frameTimeNanos;
            if (dt <= 0f) {
                Choreographer.getInstance().postFrameCallback(this);
                return;
            }
            if (dt > 0.032f) dt = 0.032f;

            // Substep if frame delta is >16ms so stiff springs remain unconditionally stable on 30-60Hz panels.
            int steps = dt > 0.016f ? 2 : 1;
            float h = dt / steps;
            float k = config.stiffness;
            float c = 2f * config.dampingRatio * (float) Math.sqrt(k);
            for (int i = 0; i < steps; i++) {
                float accel = -k * (value - target) - c * velocity;
                velocity += accel * h;
                value += velocity * h;
            }

            if (Math.abs(target - value) <= settleThreshold && Math.abs(velocity) <= velocityThreshold) {
                running = false;
                value = target;
                velocity = 0f;
                if (onUpdate != null) onUpdate.onUpdate(value);
                Runnable end = this.onEnd;
                this.onEnd = null;
                if (end != null) end.run();
                return;
            }

            if (onUpdate != null) onUpdate.onUpdate(value);
            Choreographer.getInstance().postFrameCallback(this);
        }
    }

    static final class Haptics {
        private Haptics() {}

        static void tick(View view) {
            if (view != null) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }

        static void click(View view) {
            if (view != null) view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        }

        static void confirm(View view) {
            if (view != null) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
        }

        static void reject(View view) {
            if (view != null) view.performHapticFeedback(HapticFeedbackConstants.REJECT);
        }

        static void gestureStart(View view) {
            if (view != null) view.performHapticFeedback(HapticFeedbackConstants.GESTURE_START);
        }

        static void gestureEnd(View view) {
            if (view != null) view.performHapticFeedback(HapticFeedbackConstants.GESTURE_END);
        }

        static void toggle(View view, boolean on) {
            if (view == null) return;
            if (Build.VERSION.SDK_INT >= 34) {
                view.performHapticFeedback(on ? HapticFeedbackConstants.TOGGLE_ON : HapticFeedbackConstants.TOGGLE_OFF);
            } else {
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
        }
    }

    private SpringEngine() {}

    private static Spring getOrCreateViewSpring(View view, int tagKey, float initial,
            SpringConfig config, float posThreshold, float velThreshold, ViewUpdate update) {
        Object existing = view.getTag(tagKey);
        Spring spring = existing instanceof Spring ? (Spring) existing : null;
        if (spring == null) {
            spring = new Spring(initial, config, new WeakViewListener(view, update));
            spring.setThresholds(posThreshold, velThreshold);
            view.setTag(tagKey, spring);
        } else {
            spring.setConfig(config);
            spring.setThresholds(posThreshold, velThreshold);
            if (!spring.isRunning() || Math.abs(spring.getValue() - initial) > 1e-4f) {
                spring.syncFromExternal(initial);
            }
        }
        return spring;
    }

    static Spring animateScale(View view, float targetScale, SpringConfig config, Runnable onEnd) {
        if (view == null) return null;
        Spring spring = getOrCreateViewSpring(
                view,
                R.id.syz_spring_scale,
                view.getScaleX(),
                config,
                SCALE_POS_THRESHOLD,
                SCALE_VEL_THRESHOLD,
                (target, value) -> {
                    target.setScaleX(value);
                    target.setScaleY(value);
                });
        spring.setOnEnd(onEnd);
        spring.animateTo(targetScale);
        return spring;
    }

    static Spring animateTranslationX(View view, float targetX, SpringConfig config, Runnable onEnd) {
        if (view == null) return null;
        Spring spring = getOrCreateViewSpring(
                view,
                R.id.syz_spring_tx,
                view.getTranslationX(),
                config,
                TRANSLATE_POS_THRESHOLD,
                TRANSLATE_VEL_THRESHOLD,
                View::setTranslationX);
        spring.setOnEnd(onEnd);
        spring.animateTo(targetX);
        return spring;
    }

    static Spring animateTranslationY(View view, float targetY, SpringConfig config, Runnable onEnd) {
        if (view == null) return null;
        Spring spring = getOrCreateViewSpring(
                view,
                R.id.syz_spring_ty,
                view.getTranslationY(),
                config,
                TRANSLATE_POS_THRESHOLD,
                TRANSLATE_VEL_THRESHOLD,
                View::setTranslationY);
        spring.setOnEnd(onEnd);
        spring.animateTo(targetY);
        return spring;
    }

    static void attachPress(View view) {
        attachPress(view, DEFAULT_PRESS_SCALE);
    }

    static void attachPress(View view, float pressedScale) {
        if (view == null) return;
        view.setOnTouchListener((target, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (!target.isEnabled()) return false;
                animateScale(target, pressedScale, SNAPPY, null);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (target.isEnabled() || target.getTag(R.id.syz_spring_scale) != null) {
                    animateScale(target, 1f, SNAPPY, null);
                }
            }
            return false;
        });
    }

    static void animateList(android.widget.AbsListView list) {
        list.setOnScrollChangeListener(new View.OnScrollChangeListener() {
            int last = -1;
            long lastTick;
            @Override public void onScrollChange(View v,int x,int y,int oldX,int oldY) {
                int first = list.getFirstVisiblePosition(), previous = last;
                last = first;
                if (previous < 0 || previous == first || !list.isInTouchMode() || list.getChildCount()==0) return;
                boolean down = first > previous;
                View edge = list.getChildAt(down ? list.getChildCount()-1 : 0);
                if (ValueAnimator.areAnimatorsEnabled() && edge != null) {
                    edge.setTranslationY((down ? 1 : -1)*SyzweftDesign.dp(v.getContext(),5));
                    edge.animate().translationY(0).setDuration(140).start();
                }
                long now = android.os.SystemClock.uptimeMillis();
                if (first==0 && previous==1 && now-lastTick>500) { Haptics.tick(v); lastTick=now; }
            }
        });
    }
}
