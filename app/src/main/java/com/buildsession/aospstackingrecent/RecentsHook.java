package com.buildsession.aospstackingrecent;

import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.os.SystemClock;
import android.animation.TimeInterpolator;
import android.view.animation.LinearInterpolator;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.XC_MethodHook;

/**
 * 核心 Hook 逻辑，通过修改 RecentsView 实现多任务界面的卡片堆叠视觉效果。
 */
public class RecentsHook {
    private static final String PREFS_NAME = "com.buildsession.aospstackingrecent_preferences";
    private static final String KEY_SPACING = "card_spacing_factor";
    private static final String KEY_TIGHTNESS = "card_tightness_factor";
    private static final float DEFAULT_SPACING = 4.7f;
    private static final float DEFAULT_TIGHTNESS = 0.72f;
    private static final long DEBUG_LOG_THROTTLE_MS = 1500;
    private static final float DISMISS_FILL_SHIFT_FACTOR = 0.75f;
    // Dismiss timing. Raise for slower animations, lower for snappier ones.
    private static final long MIN_DISMISS_DURATION_MS = 280;
    // Neighbours finish filling the gap after the card travels this share of its height (was 0.35).
    private static final float DISMISS_FULL_PROGRESS_HEIGHT = 0.85f;
    private static final long PREFS_RELOAD_INTERVAL_MS = 1000;
    // How long the remaining cards take to glide into place after one is removed.
    private static final long SETTLE_DURATION_MS = 260;
    private static final boolean DISMISS_HAPTIC = true;

    private long lastPrefsReloadUptime;
    private final ThreadLocal<Boolean> inDismissRelease = new ThreadLocal<>();

    private final ClassLoader classLoader;
    private final XSharedPreferences prefs;

    private Class<?> recentsViewClass;
    private Class<?> taskViewClass;
    private Class<?> orientationHandlerClass;
    
    private Field persistentTranslationXField;
    private Field nonGridTranslationXField;
    private Field dismissTranslationXField;
    
    private Method getPagedOrientationHandlerMethod;
    private Method getPrimaryScrollMethod;
    private Method getMeasuredSizeMethod;
    private Method getChildStartMethod;
    private Method getOffsetAdjustmentMethod;

    public RecentsHook(ClassLoader classLoader) {
        this.classLoader = classLoader;
        this.prefs = new XSharedPreferences("com.buildsession.aospstackingrecent");
        
        try {
            java.io.File file = this.prefs.getFile();
            XposedBridge.log("AOSPStackingRecent: Checking prefs at: " + file.getAbsolutePath());
            if (file.exists()) {
                XposedBridge.log("AOSPStackingRecent: Prefs file found. Readable: " + file.canRead());
            } else {
                XposedBridge.log("AOSPStackingRecent: Prefs file NOT found! This usually means MainActivity hasn't saved settings yet or permissions are restricted.");
            }
        } catch (Throwable t) {
            XposedBridge.log("AOSPStackingRecent: Error checking prefs file: " + t.getMessage());
        }
    }

    public void initHooks() {
        XposedBridge.log("AOSPStackingRecent: Initializing hooks for ClassLoader: " + classLoader);
        try {
            recentsViewClass = XposedHelpers.findClassIfExists("com.android.quickstep.views.RecentsView", classLoader);
            taskViewClass = XposedHelpers.findClassIfExists("com.android.quickstep.views.TaskView", classLoader);
            orientationHandlerClass = XposedHelpers.findClassIfExists("com.android.launcher3.touch.PagedOrientationHandler", classLoader);

            if (recentsViewClass == null || taskViewClass == null || orientationHandlerClass == null) {
                XposedBridge.log("AOSPStackingRecent: Critical classes not found, aborting.");
                return;
            }

            hookDismissReleaseDuration();
            hookSettleAnimation();

            // Probing Fields
            persistentTranslationXField = findField(taskViewClass, "persistentTranslationX", "mPersistentTranslationX");
            nonGridTranslationXField = findField(taskViewClass, "nonGridTranslationX", "mNonGridTranslationX");
            dismissTranslationXField = findField(taskViewClass, "dismissTranslationX", "mDismissTranslationX");

            // Probing Methods
            getPagedOrientationHandlerMethod = findMethod(recentsViewClass, "getPagedOrientationHandler");
            getPrimaryScrollMethod = findMethod(orientationHandlerClass, "getPrimaryScroll", View.class);
            getMeasuredSizeMethod = findMethod(orientationHandlerClass, "getMeasuredSize", View.class);
            getChildStartMethod = findMethod(orientationHandlerClass, "getChildStart", View.class);
            
            // Hook getOffsetAdjustment to report our stack offset to Launcher's layout/snapping logic.
            // This ensures that snap-to-page and hit-testing work correctly with our shifts.
            Method getOffsetAdjustmentMethod = findMethod(taskViewClass, "getOffsetAdjustment");
            if (getOffsetAdjustmentMethod != null) {
                XposedBridge.hookMethod(getOffsetAdjustmentMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        View child = (View) param.thisObject;
                        Float extra = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_stack_offset");
                        if (extra != null && extra != 0f) {
                            float original = (float) param.getResult();
                            param.setResult(original + extra);
                        }
                    }
                });
                XposedBridge.log("AOSPStackingRecent: Hooked getOffsetAdjustment");
             }

             // Hook getPageSpacing to physically bring cards closer and reduce scroll distance
             Method getPageSpacingMethod = findMethod(recentsViewClass, "getPageSpacing");
             if (getPageSpacingMethod != null) {
                 XposedBridge.hookMethod(getPageSpacingMethod, new XC_MethodHook() {
                     @Override
                     protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                         reloadPrefs();
                         float spacingFactor = prefs.getFloat(KEY_SPACING, DEFAULT_SPACING);
                         int original = (int) param.getResult();
                         float deltaFactor = spacingFactor - DEFAULT_SPACING;
                         int deltaPx = Math.round(deltaFactor * 10f);
                         param.setResult(original + deltaPx - 120);
                     }
                 });
                 XposedBridge.log("AOSPStackingRecent: Hooked getPageSpacing");
             }

             // Unify entry state: Hook onStateTransitionStart and onGestureAnimationStart
             // to ensure the internal mPageSpacing field is updated before any animation
             Class<?> launcherRecentsViewClass = XposedHelpers.findClassIfExists("com.android.quickstep.views.LauncherRecentsView", classLoader);
             XC_MethodHook entryHook = new XC_MethodHook() {
                 @Override
                 protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                     updatePageSpacingField(param.thisObject);
                 }
             };

             if (launcherRecentsViewClass != null) {
                 XposedBridge.hookAllMethods(launcherRecentsViewClass, "onStateTransitionStart", entryHook);
             }
             XposedBridge.hookAllMethods(recentsViewClass, "onGestureAnimationStart", entryHook);

             // Additional hooks for early state synchronization
             XposedBridge.hookAllMethods(recentsViewClass, "onMeasure", new XC_MethodHook() {
                 @Override
                 protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                     updatePageSpacingField(param.thisObject);
                 }
             });

             XposedBridge.hookAllMethods(recentsViewClass, "onVisibilityChanged", new XC_MethodHook() {
                 @Override
                 protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                     if (param.args != null && param.args.length >= 2 && (int)param.args[1] == View.VISIBLE) {
                         updatePageSpacingField(param.thisObject);
                     }
                 }
             });

             // Ensure mPageSpacing is updated for dismiss animations too (createTaskDismissAnimation uses the field)
             Class<?> pendingAnimationClass = XposedHelpers.findClassIfExists(
                     "com.android.launcher3.anim.PendingAnimation", classLoader);
             if (pendingAnimationClass != null) {
                 Method createTaskDismissAnimationMethod = findMethod(
                         recentsViewClass,
                         "createTaskDismissAnimation",
                         pendingAnimationClass,
                         taskViewClass,
                         boolean.class,
                         boolean.class,
                         long.class,
                         boolean.class
                 );
                 if (createTaskDismissAnimationMethod != null) {
                     XposedBridge.hookMethod(createTaskDismissAnimationMethod, new XC_MethodHook() {
                         @Override
                         protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                             updatePageSpacingField(param.thisObject);
                         }
                     });
                     XposedBridge.log("AOSPStackingRecent: Hooked createTaskDismissAnimation (sync page spacing)");
                 }
             }

             // Hook TaskView.applyTranslationX and Y to inject our stack offset
            // NOTE: On many Launcher versions, applyTranslationX already calls getOffsetAdjustment().
            // If it does, our hook above handles it. If it doesn't, we might need this hook as a fallback.
            // We'll keep this hook but ONLY apply the subtraction of dismissTranslationX here,
            // to avoid double-adding the apple_stack_offset if getOffsetAdjustment is already working.
            Method applyTranslationXMethod = findMethod(taskViewClass, "applyTranslationX");
            if (applyTranslationXMethod != null) {
                XposedBridge.hookMethod(applyTranslationXMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        View child = (View) param.thisObject;
                        
                        // We restore the manual addition of apple_stack_offset here.
                        // While getOffsetAdjustment hook handles logic/snapping, 
                        // many Launcher versions don't actually call getOffsetAdjustment() 
                        // inside their applyTranslationX() implementation for the visual update.
                        Float extra = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_stack_offset");
                        if (extra != null && extra != 0f) {
                            child.setTranslationX(child.getTranslationX() + extra);
                        }
                        
                        Float settle = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_settle_x");
                        if (settle != null && settle != 0f) {
                            child.setTranslationX(child.getTranslationX() + settle);
                        }

                        // IMPORTANT: When a task is being dismissed, Launcher applies its own 'dismissTranslationX'.
                        // We counteract it because we handle the gap-filling ourselves via physical linkage.
                        boolean nativeFill = child.getParent() != null && Boolean.TRUE.equals(
                                XposedHelpers.getAdditionalInstanceField(child.getParent(), "apple_native_fill"));
                        if (!nativeFill && dismissTranslationXField != null) {
                            try {
                                float dismissTx = dismissTranslationXField.getFloat(child);
                                if (Math.abs(dismissTx) > 0.1f) {
                                    child.setTranslationX(child.getTranslationX() - dismissTx);
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                });
            }

            Method applyTranslationYMethod = findMethod(taskViewClass, "applyTranslationY");
            if (applyTranslationYMethod != null) {
                XposedBridge.hookMethod(applyTranslationYMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        View child = (View) param.thisObject;
                        Float extra = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_stack_offset_y");
                        if (extra != null && extra != 0f) {
                            child.setTranslationY(child.getTranslationY() + extra);
                        }
                    }
                });
            }

            // Hook resetViewTransforms to maintain our Z-index and force re-apply our stack translation
             Method resetViewTransformsMethod = findMethod(taskViewClass, "resetViewTransforms");
             if (resetViewTransformsMethod != null) {
                 XposedBridge.hookMethod(resetViewTransformsMethod, new XC_MethodHook() {
                     @Override
                     protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                         View child = (View) param.thisObject;
                         Float targetZ = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_target_z");
                         if (targetZ != null) {
                             child.setTranslationZ(targetZ);
                         }
                         // Re-apply our custom X/Y translation after the system reset
                         XposedHelpers.callMethod(child, "applyTranslationX");
                         XposedHelpers.callMethod(child, "applyTranslationY");
                     }
                 });
             }

            Method updateCurvePropertiesMethod = findMethod(recentsViewClass, "updateCurveProperties");
            if (updateCurvePropertiesMethod != null) {
                XposedBridge.hookMethod(updateCurvePropertiesMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        handleUpdateCurveProperties(param);
                    }
                });
                XposedBridge.log("AOSPStackingRecent: Successfully hooked updateCurveProperties");
            }

            XposedBridge.hookAllMethods(recentsViewClass, "dispatchDraw", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        Object untilObj = XposedHelpers.getAdditionalInstanceField(param.thisObject, "apple_dismiss_until");
                        if (untilObj instanceof Long) {
                            long until = (Long) untilObj;
                            if (SystemClock.uptimeMillis() < until) {
                                XposedHelpers.callMethod(param.thisObject, "updateCurveProperties");
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            XposedBridge.hookAllMethods(recentsViewClass, "createTaskDismissAnimation", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    updatePageSpacingField(param.thisObject);
                    markNativeFill(param.thisObject, param.args);
                    try {
                        if (param.args != null && param.args.length >= 5) {
                            Object durationObj = param.args[4];
                            long duration = durationObj instanceof Long ? (Long) durationObj
                                    : durationObj instanceof Integer ? ((Integer) durationObj).longValue()
                                    : 0L;
                            if (durationObj instanceof Long && duration > 0 && duration < MIN_DISMISS_DURATION_MS) {
                                duration = MIN_DISMISS_DURATION_MS;
                                param.args[4] = duration;
                            }
                            XposedHelpers.setAdditionalInstanceField(param.thisObject, "apple_dismiss_until",
                                    SystemClock.uptimeMillis() + duration + 200L);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });

            XposedBridge.hookAllMethods(recentsViewClass, "translateTaskWhenDismissed", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    handleTranslateTaskWhenDismissed(param);
                }
            });

            // Fallback for interaction: hook getTaskViewAt if getOffsetAdjustment is not enough
            Method getTaskViewAtMethod = findMethod(recentsViewClass, "getTaskViewAt", float.class, float.class);
            if (getTaskViewAtMethod != null) {
                XposedBridge.hookMethod(getTaskViewAtMethod, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                        if (param.getResult() == null) {
                            handleGetTaskViewAt(param);
                        }
                    }
                });
            }

        } catch (Throwable t) {
            XposedBridge.log("AOSPStackingRecent: Error during initHooks: " + Log.getStackTraceString(t));
        }
    }

    /** True when the card being dismissed has no card on its left to slide into its place. */
    private void markNativeFill(Object recents, Object[] args) {
        try {
            View dismissed = null;
            for (Object arg : args) {
                if (arg != null && taskViewClass.isInstance(arg)) {
                    dismissed = (View) arg;
                    break;
                }
            }
            if (dismissed == null) return;
            ViewGroup group = (ViewGroup) recents;
            boolean hasLeft = false;
            for (int i = 0; i < group.getChildCount(); i++) {
                View other = group.getChildAt(i);
                if (other != dismissed && taskViewClass.isInstance(other)
                        && other.getVisibility() == View.VISIBLE
                        && other.getLeft() < dismissed.getLeft()) {
                    hasLeft = true;
                    break;
                }
            }
            XposedHelpers.setAdditionalInstanceField(recents, "apple_native_fill", !hasLeft);
        } catch (Throwable t) {
            XposedBridge.log("AOSPStackingRecent: markNativeFill failed: " + t.getMessage());
        }
    }

    /** Glides the remaining cards from where they were last drawn to their new places. */
    private void hookSettleAnimation() {
        XposedBridge.hookAllMethods(recentsViewClass, "dispatchDraw", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                ViewGroup group = (ViewGroup) param.thisObject;
                // Hold the old positions while a removal is waiting to be animated.
                if (Boolean.TRUE.equals(XposedHelpers.getAdditionalInstanceField(group, "apple_settle_pending"))) return;
                for (int i = 0; i < group.getChildCount(); i++) {
                    View child = group.getChildAt(i);
                    if (taskViewClass.isInstance(child)) {
                        XposedHelpers.setAdditionalInstanceField(child, "apple_drawn_x",
                                child.getX() - group.getScrollX());
                    }
                }
            }
        });

        XposedBridge.hookAllMethods(recentsViewClass, "onViewRemoved", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                final ViewGroup group = (ViewGroup) param.thisObject;
                View removed = (View) param.args[0];
                if (!taskViewClass.isInstance(removed) || !group.isShown()) return;
                if (Boolean.TRUE.equals(XposedHelpers.getAdditionalInstanceField(group, "apple_settle_pending"))) return;
                XposedHelpers.setAdditionalInstanceField(group, "apple_settle_pending", true);

                if (DISMISS_HAPTIC) {
                    group.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
                }

                group.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        group.getViewTreeObserver().removeOnPreDrawListener(this);
                        XposedHelpers.setAdditionalInstanceField(group, "apple_settle_pending", false);
                        for (int i = 0; i < group.getChildCount(); i++) {
                            View child = group.getChildAt(i);
                            if (taskViewClass.isInstance(child)) startSettle(group, child);
                        }
                        return true;
                    }
                });
            }
        });
    }

    private void startSettle(ViewGroup group, final View child) {
        try {
            Float before = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_drawn_x");
            if (before == null) return;
            Object running = XposedHelpers.getAdditionalInstanceField(child, "apple_settle_anim");
            if (running instanceof android.animation.ValueAnimator) {
                ((android.animation.ValueAnimator) running).cancel();
            }
            Float old = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_settle_x");
            float now = child.getX() - group.getScrollX() - (old != null ? old : 0f);
            float delta = before - now;
            if (Math.abs(delta) < 2f || Math.abs(delta) > group.getWidth()) {
                setSettle(child, 0f);
                return;
            }
            android.animation.ValueAnimator anim = android.animation.ValueAnimator.ofFloat(delta, 0f);
            anim.setDuration(SETTLE_DURATION_MS);
            anim.setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
            anim.addUpdateListener(a -> setSettle(child, (Float) a.getAnimatedValue()));
            XposedHelpers.setAdditionalInstanceField(child, "apple_settle_anim", anim);
            setSettle(child, delta); // apply before this frame is drawn
            anim.start();
        } catch (Throwable t) {
            setSettle(child, 0f);
            XposedBridge.log("AOSPStackingRecent: settle failed: " + t.getMessage());
        }
    }

    private void setSettle(View child, float value) {
        XposedHelpers.setAdditionalInstanceField(child, "apple_settle_x", value);
        try {
            XposedHelpers.callMethod(child, "applyTranslationX");
        } catch (Throwable ignored) {
        }
    }

    private void reloadPrefs() {
        long now = SystemClock.uptimeMillis();
        if (now - lastPrefsReloadUptime < PREFS_RELOAD_INTERVAL_MS) return;
        lastPrefsReloadUptime = now;
        prefs.reload();
    }

    /** Puts a floor on the duration of the animation started when the finger lifts. */
    private void hookDismissReleaseDuration() {
        String[] controllers = {
                "com.android.launcher3.uioverrides.touchcontrollers.TaskViewTouchController",
                "com.android.launcher3.uioverrides.touchcontrollers.TaskViewTouchControllerDeprecated"
        };
        int hooked = 0;
        for (String name : controllers) {
            Class<?> c = XposedHelpers.findClassIfExists(name, classLoader);
            if (c == null) continue;
            hooked += XposedBridge.hookAllMethods(c, "onDragEnd", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    inDismissRelease.set(true);
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    inDismissRelease.set(false);
                }
            }).size();
        }
        if (hooked == 0) {
            XposedBridge.log("AOSPStackingRecent: onDragEnd not found, release duration unchanged");
            return;
        }
        XposedHelpers.findAndHookMethod(android.animation.ValueAnimator.class, "setDuration", long.class,
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (!Boolean.TRUE.equals(inDismissRelease.get())) return;
                        long d = (Long) param.args[0];
                        if (d > 0 && d < MIN_DISMISS_DURATION_MS) {
                            param.args[0] = MIN_DISMISS_DURATION_MS;
                        }
                    }
                });
        XposedBridge.log("AOSPStackingRecent: Hooked dismiss release duration");
    }

    private Field findField(Class<?> clazz, String... names) {
        for (String name : names) {
            Field f = XposedHelpers.findFieldIfExists(clazz, name);
            if (f != null) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    private Method findMethod(Class<?> clazz, String name, Class<?>... parameterTypes) {
        Method m = XposedHelpers.findMethodExactIfExists(clazz, name, (Object[]) parameterTypes);
        if (m != null) {
            m.setAccessible(true);
            return m;
        }
        return null;
    }

    private float lastSpacingFactor = -1;
    private float lastTightnessFactor = -1;
    private long lastDismissHookLogUptime;

    private void handleUpdateCurveProperties(XC_MethodHook.MethodHookParam param) {
        ViewGroup recentsView = (ViewGroup) param.thisObject;
        if (recentsView == null) return;

        try {
            if (getPagedOrientationHandlerMethod == null) return;
            Object handler = getPagedOrientationHandlerMethod.invoke(recentsView);
            if (handler == null) return;

            // Reload prefs to get dynamic changes
            reloadPrefs();
            float spacingFactor = prefs.getFloat(KEY_SPACING, DEFAULT_SPACING);
            float tightnessFactor = prefs.getFloat(KEY_TIGHTNESS, DEFAULT_TIGHTNESS);
            if (spacingFactor != lastSpacingFactor || tightnessFactor != lastTightnessFactor) {
                XposedBridge.log("AOSPStackingRecent: Parameters updated - Spacing: " + spacingFactor + ", Tightness: " + tightnessFactor);
                lastSpacingFactor = spacingFactor;
                lastTightnessFactor = tightnessFactor;
            }

            int scroll = (int) getPrimaryScrollMethod.invoke(handler, recentsView);
            int measuredSize = (int) getMeasuredSizeMethod.invoke(handler, recentsView);
            
            if (measuredSize <= 0) return; // Avoid invalid calculations on first frame

            float center = scroll + measuredSize / 2f;
            
            // Physics Linkage Fallback:
            // When entering from an app, scroll is often 0 initially while the 'Running Task' 
            // is actually the primary focus. We use the running task's logical center 
            // as our reference to prevent all cards from overlapping at the beginning.
            try {
                View runningTask = (View) XposedHelpers.callMethod(recentsView, "getRunningTaskView");
                if (runningTask != null) {
                    // Check if scroll is 0 but running task is at a later index
                    int runningIndex = (int) XposedHelpers.callMethod(recentsView, "indexOfChild", runningTask);
                    if (scroll == 0 && runningIndex > 0) {
                        int childStart = (int) getChildStartMethod.invoke(handler, runningTask);
                        int childSize = (int) getMeasuredSizeMethod.invoke(handler, runningTask);
                        center = childStart + childSize / 2f;
                    }
                }
            } catch (Throwable ignored) {}

            long nowUptime = SystemClock.uptimeMillis();
            boolean isDismissing = false;
            long dismissUntil = 0L;
            try {
                Object untilObj = XposedHelpers.getAdditionalInstanceField(recentsView, "apple_dismiss_until");
                if (untilObj instanceof Long) {
                    dismissUntil = (Long) untilObj;
                    isDismissing = nowUptime < dismissUntil;
                }
            } catch (Throwable ignored) {
            }

            int childCount = recentsView.getChildCount();

            // First pass: Calculate distance and weights for all cards
            for (int i = 0; i < childCount; i++) {
                View child = recentsView.getChildAt(i);
                if (child == null || !taskViewClass.isInstance(child)) continue;

                int childStart = (int) getChildStartMethod.invoke(handler, child);
                int childSize = (int) getMeasuredSizeMethod.invoke(handler, child);
                float childCenter = childStart + childSize / 2f;
                float distance = childCenter - center;
                float absDistance = Math.abs(distance);

                XposedHelpers.setAdditionalInstanceField(child, "apple_stack_distance", distance);
                XposedHelpers.setAdditionalInstanceField(child, "apple_stack_abs_distance", absDistance);

                // Calculate dismiss progress from both manual drag (translationY) and auto animation (alpha)
                float transY = Math.abs(child.getTranslationY());
                // DISMISS_FULL_PROGRESS_HEIGHT sets where the card counts as fully gone for layout
                float dismissThreshold = child.getHeight() * DISMISS_FULL_PROGRESS_HEIGHT;
                float linear = dismissThreshold > 0f ? clamp(transY / dismissThreshold, 0f, 1f) : 0f;
                float dragProgress = linear * linear * (3f - 2f * linear); // ease in and out
                // Compare with the alpha we set ourselves, so depth fading is not read as dismissing.
                Float ownAlpha = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_own_alpha");
                float baseAlpha = ownAlpha != null && ownAlpha > 0f ? ownAlpha : 1f;
                float alphaProgress = clamp(1.0f - child.getAlpha() / baseAlpha, 0f, 1f);
                
                // Total progress is the maximum of drag and alpha animations
                float totalProgress = Math.max(dragProgress, alphaProgress);
                XposedHelpers.setAdditionalInstanceField(child, "apple_dismiss_progress", totalProgress);
                
                // If it's completely gone, weight is 0. Otherwise, it's 1.0 -> 0.0
                float weight = (child.getVisibility() != View.VISIBLE || child.getAlpha() < 0.05f) ? 0f : (1.0f - totalProgress);
                XposedHelpers.setAdditionalInstanceField(child, "apple_layout_weight", weight);
            }

            // Second pass: Apply physics and calculate smooth rank-based positions
            for (int i = 0; i < childCount; i++) {
                View child = recentsView.getChildAt(i);
                if (child == null || !taskViewClass.isInstance(child)) continue;

                Float distanceObj = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_stack_distance");
                Float weightObj = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_layout_weight");
                if (distanceObj == null || weightObj == null) continue;

                float originalDistance = distanceObj;
                float selfWeight = weightObj;

                // Reset for gone cards
                if (selfWeight <= 0f && (child.getVisibility() != View.VISIBLE || child.getAlpha() < 0.01f)) {
                    XposedHelpers.setAdditionalInstanceField(child, "apple_stack_offset", 0f);
                    XposedHelpers.setAdditionalInstanceField(child, "apple_target_z", 0f);
                    continue;
                }

                if (originalDistance < 0) { // Left side stacking
                    float effectiveRank = 0f;
                    float dismissPullProgress = 0f; 
                    
                    for (int j = 0; j < childCount; j++) {
                        View other = recentsView.getChildAt(j);
                        if (other == null || other == child || !taskViewClass.isInstance(other)) continue;
                        
                        Float otherDistance = (Float) XposedHelpers.getAdditionalInstanceField(other, "apple_stack_distance");
                        Float otherWeight = (Float) XposedHelpers.getAdditionalInstanceField(other, "apple_layout_weight");
                        Float otherProgress = (Float) XposedHelpers.getAdditionalInstanceField(other, "apple_dismiss_progress");
                        if (otherDistance == null || otherWeight == null || otherProgress == null) continue;

                        // Rank: Only count visible cards that are NOT being dismissed.
                        // We use a smooth transition (100px range) instead of a 1px hard cut to avoid jitter.
                        if (otherDistance > originalDistance && otherWeight > 0.01f) {
                            float rankWeight = clamp((otherDistance - 50f) / 100f, 0f, 1f);
                            if (rankWeight < 1.0f) {
                                effectiveRank += otherWeight * (1.0f - rankWeight);
                            }
                        }

                        // Pull: ONLY count cards actively being swiped up
                        // We restrict this to cards between us and the focus center (plus a buffer)
                        // to avoid right-side dismissals from pulling left-side cards.
                        if (otherDistance > originalDistance && otherDistance < 50f && otherProgress > 0.01f) {
                            dismissPullProgress += (1.0f - otherWeight);
                        }
                    }

                    // --- PHYSICAL LINKAGE CORE ---
                    float scrollUnit = 0f;
                    Object savedStep = XposedHelpers.getAdditionalInstanceField(recentsView, "apple_last_scroll_step");
                    if (savedStep instanceof Float) {
                        scrollUnit = (Float) savedStep;
                    }

                    if (scrollUnit <= 0) {
                        scrollUnit = measuredSize * 0.75f;
                    }

                    // Pull Unloading Mechanism:
                    // As the card approaches the physical center (originalDistance -> 0), 
                    // we fade out the virtual pull because the manual scroll has "filled the gap".
                    float pullFade = clamp(-originalDistance / scrollUnit, 0f, 1f);
                    float effectivePull = dismissPullProgress * scrollUnit * pullFade;
                    
                    // virtualDistance should be 0 when at center
                    float virtualDistance = originalDistance + effectivePull;
                    float absVirtualDistance = Math.abs(virtualDistance);
                    
                    float peek = clamp(spacingFactor * 14f, measuredSize * 0.03f, measuredSize * 0.12f);
                    float stackTarget = -effectiveRank * peek;

                    float baseK = spacingFactor * 55f;
                    float exponent = 1.20f + (tightnessFactor * 0.80f) + (effectiveRank * 0.05f);
                    float hill = (float) (1.0 / (1.0 + Math.pow(absVirtualDistance / baseK, exponent)));

                    float finalTargetPos = (virtualDistance * hill) + (stackTarget * (1f - hill));
                    float extraTranslation = finalTargetPos - originalDistance;
                    
                    // Use higher responsiveness for manual scrolling.
                    // Only use smooth lerp when the card is being pulled purely by a dismissal.
                    Float currentOffsetObj = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_stack_offset");
                    float currentOffset = currentOffsetObj != null ? currentOffsetObj : 0f;
                    
                    // If the user is actively scrolling (originalDistance changing) or near center, 
                    // increase responsiveness to 1.0.
                    // We also blend the lerp factor to avoid sudden jumps.
                    float targetLerp = (dismissPullProgress > 0.01f && absVirtualDistance > 30f) ? 0.72f : 1.0f;
                    float lerpFactor = currentOffsetObj != null ? 
                            (0.85f * targetLerp + 0.15f * 1.0f) : targetLerp; // Slight bias towards stability
                    
                    float smoothedOffset = currentOffset + (extraTranslation - currentOffset) * lerpFactor;

                    XposedHelpers.setAdditionalInstanceField(child, "apple_stack_offset", smoothedOffset);
                    
                    // Manually trigger property update
                    XposedHelpers.callMethod(child, "applyTranslationX");
                    
                    // Visual effects (Scale/Alpha) also use virtual distance for perfect synchronization
                    float visualProgress = Math.min(1.0f, absVirtualDistance / (measuredSize * 2.5f));
                    float scale = 1.0f - (visualProgress * 0.20f);
                    child.setScaleX(scale);
                    child.setScaleY(scale);
                    float stackAlpha = 1.0f - (visualProgress * 0.2f);
                    child.setAlpha(stackAlpha);
                    XposedHelpers.setAdditionalInstanceField(child, "apple_own_alpha", stackAlpha);

                    XposedHelpers.setAdditionalInstanceField(child, "apple_child_index", effectiveRank);
                    float targetZ = 100f - effectiveRank;
                    XposedHelpers.setAdditionalInstanceField(child, "apple_target_z", targetZ);
                    child.setTranslationZ(targetZ);
                } else {
                    // Right side cards: stable anchor
                    float dismissPullProgressRight = 0f;
                    for (int j = 0; j < childCount; j++) {
                        View other = recentsView.getChildAt(j);
                        if (other == null || other == child || !taskViewClass.isInstance(other)) continue;
                        Float otherDistance = (Float) XposedHelpers.getAdditionalInstanceField(other, "apple_stack_distance");
                        Float otherWeight = (Float) XposedHelpers.getAdditionalInstanceField(other, "apple_layout_weight");
                        Float otherProgress = (Float) XposedHelpers.getAdditionalInstanceField(other, "apple_dismiss_progress");
                        if (otherDistance == null || otherWeight == null || otherProgress == null) continue;

                        // If a card closer to the center is being dismissed, pull this card left.
                         // We ONLY do this if the dismissed card is also on the right side (dist > 50).
                         // If the center card is dismissed, only left cards should move right.
                         if (otherDistance < originalDistance && otherDistance > 50f && otherProgress > 0.01f) {
                             dismissPullProgressRight += (1.0f - otherWeight);
                         }
                    }

                    float scrollUnit = 0f;
                    Object savedStep = XposedHelpers.getAdditionalInstanceField(recentsView, "apple_last_scroll_step");
                    if (savedStep instanceof Float) {
                        scrollUnit = (Float) savedStep;
                    }
                    if (scrollUnit <= 0) {
                        scrollUnit = measuredSize * 0.75f;
                    }

                    // Pull Unloading Mechanism for Right Side:
                    // We use a simpler pull for the right side to maintain spacing between cards.
                    float effectivePull = -dismissPullProgressRight * scrollUnit;
                    float virtualDistance = originalDistance + effectivePull;
                    float absVirtualDistance = Math.abs(virtualDistance);

                    boolean isLastChild = (i == childCount - 1);
                    float targetZ = isLastChild ? 200f : (150f - i);
                    XposedHelpers.setAdditionalInstanceField(child, "apple_target_z", targetZ);
                    child.setTranslationZ(targetZ);

                    // Increase negative translation to pull right cards closer
                    float peekRightMax = clamp(spacingFactor * 35f, measuredSize * 0.08f, measuredSize * 0.25f);
                    float decayFactor = Math.min(1.0f, absVirtualDistance / (measuredSize * 0.8f)); 
                    float extraTranslation = (-peekRightMax * decayFactor) + effectivePull;
                    
                    Float currentOffsetRightObj = (Float) XposedHelpers.getAdditionalInstanceField(child, "apple_stack_offset");
                    float currentOffsetRight = currentOffsetRightObj != null ? currentOffsetRightObj : 0f;
                    
                    // Higher responsiveness for dismiss animations
                    float targetLerp = (dismissPullProgressRight > 0.01f && absVirtualDistance > 30f) ? 0.72f : 1.0f;
                    float smoothedOffset = currentOffsetRight + (extraTranslation - currentOffsetRight) * (0.4f * targetLerp + 0.6f * 1.0f);

                    XposedHelpers.setAdditionalInstanceField(child, "apple_stack_offset", smoothedOffset);
                    XposedHelpers.callMethod(child, "applyTranslationX");

                    // Scale logic: make it slightly LARGER as it moves right to create depth hierarchy
                    float progress = Math.min(1.0f, absVirtualDistance / (measuredSize * 1.5f));
                    float scale = 1.0f + (progress * 0.04f); 
                    child.setScaleX(scale);
                    child.setScaleY(scale);
                    float stackAlpha = 1.0f - (progress * 0.02f);
                    child.setAlpha(stackAlpha);
                    XposedHelpers.setAdditionalInstanceField(child, "apple_own_alpha", stackAlpha);
                }

                if (!isDismissing && dismissTranslationXField != null) {
                    try {
                        Object targetObj = XposedHelpers.getAdditionalInstanceField(child, "apple_dismiss_target");
                        if (targetObj instanceof Integer) {
                            float dismissTx = dismissTranslationXField.getFloat(child);
                            if (Math.abs(dismissTx) < 0.1f) {
                                XposedHelpers.setAdditionalInstanceField(child, "apple_dismiss_target", null);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            // log once
        }
    }

    private void handleTranslateTaskWhenDismissed(XC_MethodHook.MethodHookParam param) {
        try {
            long now = SystemClock.uptimeMillis();
            if (now - lastDismissHookLogUptime > DEBUG_LOG_THROTTLE_MS) {
                lastDismissHookLogUptime = now;
                XposedBridge.log("AOSPStackingRecent: translateTaskWhenDismissed hooked");
            }

            if (param.args == null || param.args.length < 6) {
                return;
            }
            View view = (View) param.args[0];
            if (view == null || taskViewClass == null || !taskViewClass.isInstance(view)) {
                return;
            }
            int indexDiff = (int) param.args[1];
            int scrollDiffPerPage = (int) param.args[2];
            Object pendingAnimation = param.args[3];
            int index = (int) param.args[5];

            reloadPrefs();
            float spacingFactor = prefs.getFloat(KEY_SPACING, DEFAULT_SPACING);

            float animationStartProgress = clamp(0.35f + 0.04f * indexDiff, 0f, 1f);
            float animationEndProgress = 1f;
            TimeInterpolator clampedInterpolator = clampToProgress(new LinearInterpolator(),
                    animationStartProgress, animationEndProgress);

            Object translationProperty = XposedHelpers.callMethod(view, "getPrimaryDismissTranslationProperty");

            int[] mDismissPrimaryTranslations = (int[]) XposedHelpers.getObjectField(param.thisObject, "mDismissPrimaryTranslations");
            if (mDismissPrimaryTranslations != null && index >= 0 && index < mDismissPrimaryTranslations.length) {
                mDismissPrimaryTranslations[index] = scrollDiffPerPage;
            }

            XposedHelpers.setAdditionalInstanceField(view, "apple_dismiss_target", scrollDiffPerPage);
            XposedHelpers.setAdditionalInstanceField(param.thisObject, "apple_last_scroll_step", (float)scrollDiffPerPage);
            XposedHelpers.callMethod(pendingAnimation, "setFloat", view, translationProperty,
                    (float) scrollDiffPerPage, clampedInterpolator);

            try {
                long duration = 350L;
                try {
                    Object d = XposedHelpers.callMethod(pendingAnimation, "getDuration");
                    if (d instanceof Long) {
                        duration = (Long) d;
                    } else if (d instanceof Integer) {
                        duration = ((Integer) d).longValue();
                    }
                } catch (Throwable ignored) {
                }
                Object untilObj = XposedHelpers.getAdditionalInstanceField(param.thisObject, "apple_dismiss_until");
                long until = untilObj instanceof Long ? (Long) untilObj : 0L;
                long newUntil = SystemClock.uptimeMillis() + duration + 200L;
                if (newUntil > until) {
                    XposedHelpers.setAdditionalInstanceField(param.thisObject, "apple_dismiss_until", newUntil);
                }
            } catch (Throwable ignored) {
            }

            boolean mEnableDrawingLiveTile = XposedHelpers.getBooleanField(param.thisObject, "mEnableDrawingLiveTile");
            if (mEnableDrawingLiveTile && (boolean)XposedHelpers.callMethod(view, "isRunningTask")) {
                XposedHelpers.callMethod(pendingAnimation, "addOnFrameCallback", (Runnable) () -> {
                    try {
                        XposedHelpers.callMethod(param.thisObject, "redrawLiveTile");
                    } catch (Exception ignored) {}
                });
            }

            try {
                Object added = XposedHelpers.getAdditionalInstanceField(pendingAnimation, "apple_curve_framecb");
                if (!(added instanceof Boolean) || !((Boolean) added)) {
                    XposedHelpers.setAdditionalInstanceField(pendingAnimation, "apple_curve_framecb", true);
                    XposedHelpers.callMethod(pendingAnimation, "addOnFrameCallback", (Runnable) () -> {
                        try {
                            XposedHelpers.callMethod(param.thisObject, "updateCurveProperties");
                        } catch (Throwable ignored) {
                        }
                    });
                }
            } catch (Throwable ignored) {
            }

            // We NO LONGER set param.setResult(null) here.
            // Letting the original method run ensures Launcher3 updates its internal state correctly,
            // which is critical for snapping-to-page logic when a dismiss is canceled.
        } catch (Throwable t) {
            XposedBridge.log("AOSPStackingRecent: Error in handleTranslateTaskWhenDismissed: " + t.getMessage());
        }
    }

    private static TimeInterpolator clampToProgress(TimeInterpolator base, float start, float end) {
        final float s = clamp(start, 0f, 1f);
        final float e = clamp(end, 0f, 1f);
        if (e <= s) {
            return input -> input < s ? 0f : 1f;
        }
        return input -> {
            if (input <= s) return 0f;
            if (input >= e) return 1f;
            float t = (input - s) / (e - s);
            t = clamp(t, 0f, 1f);
            return base.getInterpolation(t);
        };
    }

    private static float clamp(float value, float min, float max) {
        if (value < min) return min;
        if (value > max) return max;
        return value;
    }

    private void handleGetTaskViewAt(XC_MethodHook.MethodHookParam param) {
        ViewGroup recentsView = (ViewGroup) param.thisObject;
        float x = (float) param.args[0];
        float y = (float) param.args[1];
        
        int scrollX = recentsView.getScrollX();
        int scrollY = recentsView.getScrollY();

        int childCount = recentsView.getChildCount();
        for (int i = childCount - 1; i >= 0; i--) {
            View child = recentsView.getChildAt(i);
            // Check alpha to avoid hitting invisible/dismissing cards
            if (child == null || child.getVisibility() != View.VISIBLE || child.getAlpha() < 0.2f || !taskViewClass.isInstance(child)) continue;
            
            // Calculate visual bounds in container coordinates
            float left = child.getLeft() + child.getTranslationX() - scrollX;
            float top = child.getTop() + child.getTranslationY() - scrollY;
            float width = child.getWidth() * child.getScaleX();
            float height = child.getHeight() * child.getScaleY();
            
            // Account for scale centering
            if (child.getScaleX() != 1.0f) {
                left += (child.getWidth() - width) / 2f;
            }
            if (child.getScaleY() != 1.0f) {
                top += (child.getHeight() - height) / 2f;
            }

            if (x >= left && x <= left + width && y >= top && y <= top + height) {
                param.setResult(child);
                return;
            }
        }
    }

    private void applyTranslation(View child, float translation) {
        try {
            // 1. Set the internal fields used by Launcher's own logic
            if (persistentTranslationXField != null) {
                persistentTranslationXField.set(child, translation);
            } else if (nonGridTranslationXField != null) {
                nonGridTranslationXField.set(child, translation);
            }
            
            // 2. Force the actual translationX property to update.
            // This ensures the entire view container (including background/border) moves.
            child.setTranslationX(translation);
            
            // 3. In some Launcher versions, the icon or other overlays are handled via separate fields.
            // We attempt to find and sync them if they exist.
            try {
                // If there's an IconView that needs separate translation, it might be a field in TaskView.
                // However, setting translationX on the TaskView parent usually moves the icon too.
            } catch (Exception ignored) {}

        } catch (Exception e) {
        }
    }

    private void updatePageSpacingField(Object recentsView) {
        try {
            int newSpacing;
            try {
                 newSpacing = (int) XposedHelpers.callMethod(recentsView, "getPageSpacing");
             } catch (Throwable ignored) {
                 reloadPrefs();
                 float spacingFactor = prefs.getFloat(KEY_SPACING, DEFAULT_SPACING);
                 float deltaFactor = spacingFactor - DEFAULT_SPACING;
                 newSpacing = Math.round(deltaFactor * 10f) - 120;
             }
            
            // 1. Update the mPageSpacing field in PagedView
            Field f = XposedHelpers.findFieldIfExists(recentsView.getClass(), "mPageSpacing");
            if (f == null) {
                f = XposedHelpers.findFieldIfExists(recentsView.getClass().getSuperclass(), "mPageSpacing");
            }
            
            if (f != null) {
                f.setAccessible(true);
                int oldSpacing = f.getInt(recentsView);
                if (oldSpacing != newSpacing) {
                    f.setInt(recentsView, newSpacing);
                    
                    // 2. Clear mPageScrolls to force re-calculation ONLY if spacing changed.
                    // IMPORTANT: We avoid clearing this if a gesture is active (running task exists)
                    // to prevent the "overlap and snap" flicker during the transition.
                    boolean isGestureActive = false;
                    try {
                        Object runningTask = XposedHelpers.callMethod(recentsView, "getRunningTaskView");
                        isGestureActive = (runningTask != null);
                    } catch (Throwable ignored) {}

                    if (!isGestureActive) {
                         Field scrollsField = XposedHelpers.findFieldIfExists(recentsView.getClass().getSuperclass(), "mPageScrolls");
                         if (scrollsField == null) {
                             scrollsField = XposedHelpers.findFieldIfExists(recentsView.getClass(), "mPageScrolls");
                         }
                         
                         if (scrollsField != null) {
                             scrollsField.setAccessible(true);
                             scrollsField.set(recentsView, null);
                         }
                     }
                }
            }
        } catch (Throwable ignored) {}
    }
}
