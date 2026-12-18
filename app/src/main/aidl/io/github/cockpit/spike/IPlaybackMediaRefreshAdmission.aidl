package io.github.cockpit.spike;

/** Checks the call and player state for a queued media recorder replacement. */
interface IPlaybackMediaRefreshAdmission {
    boolean isCurrent();
}
