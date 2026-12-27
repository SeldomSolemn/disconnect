package com.seldomsolemn.disconnect;

import android.animation.ValueAnimator;
import android.transition.ChangeBounds;
import android.transition.Fade;
import android.transition.TransitionManager;
import android.transition.TransitionSet;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.Interpolator;
import android.view.animation.PathInterpolator;

/**
 * How things move, in one place: what comes in slows down as it arrives, what goes out leaves quicker, and nothing
 * takes longer than a third of a second. With Android's animations turned off everything is simply in its place.
 */
final class Motion {
    static final int QUICK = 120, OUT = 170, IN = 240;
    static final Interpolator ARRIVE = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);
    static final Interpolator LEAVE = new PathInterpolator(0.3f, 0f, 0.8f, 0.15f);
    static final Interpolator MOVE = new PathInterpolator(0.2f, 0f, 0f, 1f);

    private Motion() {}

    static boolean on() {
        return ValueAnimator.areAnimatorsEnabled();
    }

    /** Shows or hides a view with a short fade; a view already on its way there is left alone. */
    static void show(View v, boolean shown) {
        boolean wanted = v.getTag(R.id.shown) == null ? v.getVisibility() == View.VISIBLE : (Boolean) v.getTag(R.id.shown);
        if (wanted == shown) return;
        v.setTag(R.id.shown, shown);
        v.animate().cancel();
        if (!on() || !v.isLaidOut() && !shown) {
            v.setAlpha(1f);
            v.setVisibility(shown ? View.VISIBLE : View.GONE);
            return;
        }
        if (shown) {
            if (v.getVisibility() != View.VISIBLE) v.setAlpha(0f);
            v.setVisibility(View.VISIBLE);
            v.animate().alpha(1f).setDuration(OUT).setInterpolator(MOVE).withEndAction(null).start();
        } else {
            v.animate().alpha(0f).setDuration(QUICK).setInterpolator(LEAVE).withEndAction(() -> {
                if (Boolean.FALSE.equals(v.getTag(R.id.shown))) v.setVisibility(View.GONE);
                v.setAlpha(1f);
            }).start();
        }
    }

    /** A new message or card: fades in while it rises a little. */
    static void enter(View v) {
        if (!on()) return;
        v.setAlpha(0f);
        v.setTranslationY(Ui.dp(v.getContext(), 10));
        v.animate().alpha(1f).translationY(0).setDuration(IN).setInterpolator(ARRIVE).start();
    }

    /** The next change to what is inside {@code group} is animated: rows that open, close or move. */
    static void change(ViewGroup group) {
        if (!on() || !group.isLaidOut()) return;
        TransitionSet set = new TransitionSet().addTransition(new ChangeBounds()).addTransition(new Fade(Fade.IN));
        set.setOrdering(TransitionSet.ORDERING_TOGETHER).setDuration(200).setInterpolator(MOVE);
        TransitionManager.beginDelayedTransition(group, set);
    }
}
