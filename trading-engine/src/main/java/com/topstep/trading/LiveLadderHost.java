package com.topstep.trading;

import com.topstep.trading.domain.AccountState;
import com.topstep.trading.domain.Trade;
import com.topstep.trading.event.EventBus;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.execution.BracketOrderManager;
import com.topstep.trading.execution.ExecutionEngine;
import com.topstep.trading.execution.LadderEntryManager;

import java.time.Instant;
import java.util.function.BiConsumer;
import java.util.function.ObjDoubleConsumer;

/** V7: the LIVE account bookkeeping around a laddered entry (the bracket funnel books normal exits). */
class LiveLadderHost implements LadderEntryManager.Host {

    private final AccountState account;
    private final ExecutionEngine execution;
    private final EventBus bus;
    private final ObjDoubleConsumer<StrategySignalEvent> opened;
    private final BiConsumer<StrategySignalEvent, BracketOrderManager.BracketOrder> scaledIn;
    private final BiConsumer<StrategySignalEvent, String> releaseLatch;
    private final ObjDoubleConsumer<String> positionClosed;
    private final BiConsumer<String, String> critical;

    LiveLadderHost(AccountState account, ExecutionEngine execution, EventBus bus,
                   ObjDoubleConsumer<StrategySignalEvent> opened,
                   BiConsumer<StrategySignalEvent, BracketOrderManager.BracketOrder> scaledIn,
                   BiConsumer<StrategySignalEvent, String> releaseLatch,
                   ObjDoubleConsumer<String> positionClosed, BiConsumer<String, String> critical) {
        this.account = account;
        this.execution = execution;
        this.bus = bus;
        this.opened = opened;
        this.scaledIn = scaledIn;
        this.releaseLatch = releaseLatch;
        this.positionClosed = positionClosed;
        this.critical = critical;
    }

    @Override
    public void onOpened(StrategySignalEvent signal, double price) { opened.accept(signal, price); }

    @Override
    public void onScaledIn(StrategySignalEvent signal, BracketOrderManager.BracketOrder bracket) {
        scaledIn.accept(signal, bracket);
    }

    @Override
    public void onUnfilled(StrategySignalEvent signal, String reason) { releaseLatch.accept(signal, reason); }

    @Override
    public void onLateFillClosed(StrategySignalEvent s, int quantity, double entry, double exit, boolean partOfTrade) {
        double pnl = LiveEngineRunner.calculatePnl(s.getSymbol(), entry, exit, quantity, s.getSide());
        account.recordRealizedPnL(pnl);
        Trade leg = Trade.builder().symbol(s.getSymbol()).side(s.getSide()).quantity(quantity)
                .entryPrice(entry).exitPrice(exit).entryTime(Instant.now()).exitTime(Instant.now())
                .realizedPnL(pnl).tier(s.getTier()).notes("Late entry fill closed by market").build();
        if (partOfTrade && account.hasPosition(s.getSymbol())) {
            execution.recordExternalPartial(leg);   // joins the entry's one Trade when it closes
            return;
        }
        execution.recordExternalTrade(leg);
        if (partOfTrade) return;   // that trade was counted and its close event published already
        positionClosed.accept(s.getSymbol(), pnl);
        account.recordTradeCompleted(pnl);
        bus.publish(new PositionClosedEvent(s.getSymbol(), pnl, pnl > 0, Instant.now()));
    }

    @Override
    public void onCritical(String symbol, String why) { critical.accept(symbol, why); }
}
