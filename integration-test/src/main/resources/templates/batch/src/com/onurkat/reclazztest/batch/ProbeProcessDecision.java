package com.onurkat.reclazztest.batch;

import de.hybris.platform.processengine.action.AbstractSimpleDecisionAction;
import de.hybris.platform.processengine.model.BusinessProcessModel;

public class ProbeProcessDecision extends AbstractSimpleDecisionAction<BusinessProcessModel> {
    @Override
    public Transition executeAction(BusinessProcessModel process) {
        return Transition.OK;
    }
}
