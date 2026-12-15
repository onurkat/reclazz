package com.onurkat.reclazztest.batch;

import de.hybris.platform.workflow.jobs.AutomatedWorkflowTemplateJob;
import de.hybris.platform.workflow.model.WorkflowActionModel;
import de.hybris.platform.workflow.model.WorkflowDecisionModel;

public class WorkflowChoiceProbe implements AutomatedWorkflowTemplateJob {
    @Override
    public WorkflowDecisionModel perform(WorkflowActionModel action) {
        String selected = "choice-A";
        return action.getDecisions().stream().filter(d -> selected.equals(d.getCode())).findFirst().orElseThrow();
    }
}
