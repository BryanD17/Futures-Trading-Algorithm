package com.topstep.trading.execution;

import com.topstep.trading.connector.BracketBroker;

import java.nio.file.Path;
import java.util.function.LongSupplier;

/** Opens the clock / backoff test hooks of this package to the LIVE wiring tests. */
public final class LadderTestAccess {
    private LadderTestAccess() {}

    public static BracketOrderManager brackets(BracketBroker broker, LongSupplier clock) {
        BracketOrderManager m = new BracketOrderManager(broker);
        m.setRetryBackoffMs(0);
        m.setClock(clock);
        return m;
    }

    public static LadderEntryManager ladders(BracketBroker broker, BracketOrderManager brackets, ExecutionEngine exec,
                                             LadderEntryManager.Host host, Path store, LongSupplier clock) {
        return new LadderEntryManager(broker, brackets, exec, host, store, clock);
    }
}
