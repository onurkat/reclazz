package com.onurkat.reclazztest.batch;

import de.hybris.platform.cronjob.enums.CronJobResult;
import de.hybris.platform.cronjob.enums.CronJobStatus;
import de.hybris.platform.cronjob.model.CronJobModel;
import de.hybris.platform.servicelayer.cronjob.AbstractJobPerformable;
import de.hybris.platform.servicelayer.cronjob.PerformResult;
import org.springframework.stereotype.Component;

@Component("reclazzRecurringProbeJob")
public class RecurringProbeJob extends AbstractJobPerformable<CronJobModel> {
    public PerformResult perform(CronJobModel cron) {
        var fire = RecurringFireLedger.forCode(cron.getCode()).start("body-A");
        fire.awaitRelease();
        fire.finish("body-A");
        return new PerformResult(CronJobResult.SUCCESS, CronJobStatus.FINISHED);
    }
}
