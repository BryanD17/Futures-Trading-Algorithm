package com.topstep.trading.advice;

import java.util.ArrayList;
import java.util.List;

/** The one place advisors are created. Order matters: later advisors see earlier features, the model is last. */
public final class Advisors {

    private Advisors() {}

    /** A chain with every advisor that exists; which ones act is decided by {@code advisor.<name>.mode}. */
    public static AdvisorChain defaultChain() {
        List<SignalAdvisor> list = new ArrayList<>();
        list.add(NewsAdvisor.configured());   // news
        list.add(new TrendAdvisor());   // trend
        list.add(new OrderFlowAdvisor());   // orderflow
        list.add(new GexAdvisor());   // gex
        list.add(new ModelAdvisor());   // model
        return new AdvisorChain(list);
    }
}
