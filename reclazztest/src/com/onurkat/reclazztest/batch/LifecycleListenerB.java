package com.onurkat.reclazztest.batch;

import de.hybris.platform.servicelayer.event.impl.AbstractEventListener;

public class LifecycleListenerB extends AbstractEventListener<NativeProbeEvent> {
    @Override
    protected void onEvent(NativeProbeEvent event) {
        LifecycleDelivery.record(event.getCode(), "B", this);
    }
}
