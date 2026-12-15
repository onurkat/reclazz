package com.onurkat.reclazztest.batch;

import de.hybris.platform.workflow.jobs.AutomatedWorkflowTemplateJob;
import de.hybris.platform.workflow.model.WorkflowActionModel;
import de.hybris.platform.workflow.model.WorkflowDecisionModel;

public class WorkflowControlProbe implements AutomatedWorkflowTemplateJob {
    @Override
    public WorkflowDecisionModel perform(WorkflowActionModel action) {
        return action.getDecisions().stream().filter(d -> "stable".equals(d.getCode())).findFirst().orElseThrow();
    }
}
