package com.onurkat.reclazztest.controllers;

import java.util.*;
import java.lang.management.ManagementFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.bind.annotation.*;
import com.onurkat.reclazztest.batch.ExecutionProbe;
import com.onurkat.reclazztest.batch.LifecycleDelivery;
import com.onurkat.reclazztest.batch.XmlProbe;

@RestController
@RequestMapping("/test/batch/listener-study")
public class LifecycleStudyController {
    @Autowired private ApplicationContext context;
    private String code(String nonce) {
        if (!nonce.matches("life-[a-f0-9]{32}")) throw new IllegalArgumentException("Expected study nonce");
        return "reclazz-batch-" + nonce;
    }
    @PostMapping("/begin")
    public void begin(@RequestParam("nonce") String nonce) { LifecycleDelivery.begin(code(nonce)); }

    @GetMapping("/read")
    public Map<String,Object> read(@RequestParam("nonce") String nonce) {
        String code=code(nonce);
        for (ApplicationContext c=context; c!=null; c=c.getParent()) {
            if (!(c instanceof ConfigurableApplicationContext owner)) continue;
            var factory=owner.getBeanFactory();
            if (!factory.containsBeanDefinition("reclazzLifecycleScalar")) continue;
            Object bean=factory.getSingleton("reclazzLifecycleListener");
            Object scalar=factory.getSingleton("reclazzLifecycleScalar");
            Object caster=factory.getSingleton("applicationEventMulticaster");
            var result=new LinkedHashMap<String,Object>();
            result.put("definition",factory.containsBeanDefinition("reclazzLifecycleListener"));
            result.put("bean",bean==null?"":bean.getClass().getSimpleName());
            result.put("beanIdentity",bean==null?0:System.identityHashCode(bean));
            result.put("owner",System.identityHashCode(c));
            result.put("multicaster",caster==null?"":caster.getClass().getName());
            result.put("value",((XmlProbe)scalar).getValue());
            result.put("jvm",ManagementFactory.getRuntimeMXBean().getStartTime());
            result.put("control",ExecutionProbe.calls(code));
            result.put("controlBody",ExecutionProbe.version(code));
            result.put("calls",LifecycleDelivery.read(code));
            return result;
        }
        throw new IllegalStateException("No fixture XML owner");
    }
    @PostMapping("/clear")
    public void clear(@RequestParam("nonce") String nonce) { LifecycleDelivery.clear(code(nonce)); }
}
