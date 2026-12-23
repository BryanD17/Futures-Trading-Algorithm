package com.topstep.trading.strategy.momentum;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProfitLockTest {

    @Test void nothingHappensBelowTwoR() {
        ProfitLock l = new ProfitLock();
        l.saw(1.99);
        assertThat(l.barCompleted(-5)).isFalse();
        assertThat(l.touched(-5)).isFalse();
    }

    @Test void theFloorMovesOnlyWhenABarCompletesAndOnlyUp() {
        ProfitLock l = new ProfitLock();
        l.saw(2.0);
        assertThat(l.touched(0)).as("not set inside the bar").isFalse();
        assertThat(l.barCompleted(1.5)).isFalse();
        assertThat(l.floor()).isEqualTo(1.0);
        l.saw(6);
        assertThat(l.touched(1.01)).isFalse();
        assertThat(l.touched(1.0)).isTrue();
        assertThat(l.barCompleted(3.5)).isFalse();
        assertThat(l.floor()).isEqualTo(3.0);
        assertThat(l.barCompleted(3.2)).isFalse();
        assertThat(l.floor()).isEqualTo(3.0);
    }

    @Test void alreadyBelowWhenSet() {
        ProfitLock l = new ProfitLock();
        l.saw(3);
        assertThat(l.barCompleted(1.5)).isTrue();
    }
}
