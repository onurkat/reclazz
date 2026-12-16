package com.onurkat.reclazztest.batch;

import de.hybris.platform.servicelayer.model.ModelService;
import de.hybris.platform.task.RetryLaterException;
import de.hybris.platform.task.TaskModel;
import de.hybris.platform.task.TaskService;

public class TaskRetryDelayProbe extends TaskChoiceProbe {
    public TaskRetryDelayProbe(ModelService models) { super(models); }

    @Override public void run(TaskService service, TaskModel task) {
        int previous = task.getRetry() == null ? 0 : task.getRetry();
        if (previous >= 2) {
            record(task, "done/" + previous);
            return;
        }
        record(task, "attempt/" + previous + "/" + System.currentTimeMillis());
        RetryLaterException retry = new RetryLaterException("Synthetic scheduled retry");
        retry.setMethod(RetryLaterException.Method.LINEAR);
        retry.setDelay(20_000L);
        retry.setRollBack(false);
        throw retry;
    }
}
