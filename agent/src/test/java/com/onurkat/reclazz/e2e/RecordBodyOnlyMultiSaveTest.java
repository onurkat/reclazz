/* Copyright 2026 Onur Kat. SPDX-License-Identifier: Apache-2.0 */
package com.onurkat.reclazz.e2e;

import com.onurkat.reclazz.e2e.harness.JavaLauncher;
import com.onurkat.reclazz.e2e.harness.WatchedApp;
import java.nio.file.*;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A body-only edit of two previously admitted records updates both records in the same JVM. */
class RecordBodyOnlyMultiSaveTest {
    @TempDir Path dir;
    private static String record(String name, int version) {
        boolean third = version >= 4 || version == 3 && name.equals("P");
        String components = version == 0 ? "int a" : third ? "int a,String b,long c" : "int a,String b";
        boolean fourth = version >= 4 && name.equals("P");
        if (fourth) components += ",boolean d";
        String constructor = version == 0 ? "" : "public " + name + "(int a){this(a,\"added\""
                + (third ? ",0L" : "") + (fourth ? ",false" : "") + ");}";
        return "package app;public record " + name + "(" + components + "){"
                + constructor + "public static int version(){return " + version + ";}}";
    }
    @Test void twoAdmittedRecordsWithOnlyBodyEditsMatchColdStart()throws Exception {
        var protocol=new RecordStockBatchAdmissionTest();protocol.dir=dir;
        Path java=JavaLauncher.resolve(Path.of(System.getProperty("reclazz.record.stock.java",Path.of(System.getProperty("java.home"),"bin","java").toString())));
        var builder=WatchedApp.in(dir).javaExecutable(java)
                .agentArgs("startupDelaySec=1,debounceMs=150,portFile="+dir.resolve("agent.port"))
                .jvmArgs("-Dprobe.dir="+dir).with("P",record("P",0)).with("Q",record("Q",0)).with("App",APP);
        if(Boolean.getBoolean("reclazz.record.unsafe.deny"))builder.jvmArgs("--sun-misc-unsafe-memory-access=deny","-Dreclazz.record.unsafe.deny=true");
        WatchedApp child=builder.start();
        try(child) {
            child.awaitOrFail("] Watching 1 directory","watch before record definitions");Files.writeString(dir.resolve("load"),"go");
            child.awaitOrFail("MULTI_BODY_READY","both physical records loaded");
            for(String name:List.of("P","Q")) {
                protocol.control("pause");child.rewrite(name,record(name,1));
                protocol.request("SCAN\nRELOAD status request=scan"+name,"RELOAD_STATE scan"+name+" status ");protocol.control("resume");
                protocol.receipt(child,name,"applied","normal");
            }
            Files.writeString(dir.resolve("admitted"),"go");child.awaitOrFail("MULTI_BODY_ADMITTED","both prior admitted shapes and bodies");
            protocol.control("pause");child.rewriteAll(Map.of("P",record("P",2),"Q",record("Q",2)));
            protocol.request("SCAN\nRELOAD status request=multiScan","RELOAD_STATE multiScan status ");protocol.control("resume");
            protocol.receipt(child,"P","applied","normal");protocol.receipt(child,"Q","applied","normal");
            Files.writeString(dir.resolve("observe"),"go");child.awaitOrFail("MULTI_BODY_DONE|errors=0|","both new bodies and admitted schemas are live");
            assertCold(java, child, "2/2/2/2");
            protocol.control("pause");
            child.rewriteAll(Map.of("P", record("P", 3), "Q", record("Q", 3)));
            protocol.request("SCAN\nRELOAD status request=mixedScan", "RELOAD_STATE mixedScan status ");
            protocol.control("resume");
            protocol.receipt(child, "P", "applied", "normal");
            protocol.receipt(child, "Q", "applied", "normal");
            Files.writeString(dir.resolve("mixed"), "go");
            child.awaitOrFail("MIXED=3/3/3/2", "one component change and one independent body edit");
            assertCold(java, child, "3/3/3/2");
            protocol.control("pause");
            child.rewriteAll(Map.of("P", record("P", 4), "Q", record("Q", 4)));
            protocol.request("SCAN\nRELOAD status request=twoShapes", "RELOAD_STATE twoShapes status ");
            protocol.control("resume");
            protocol.receipt(child, "P", "failed", "multipleRecords");
            protocol.receipt(child, "Q", "failed", "multipleRecords");
            Files.writeString(dir.resolve("rejected"), "go");
            child.awaitOrFail("KEPT=3/3/3/2", "both previous records survive an overlapping shape refusal");
        } finally {
            Path out=Path.of(System.getProperty("reclazz.record.evidenceDir",dir.toString()));Files.createDirectories(out);
            Files.write(out.resolve("multi-body-"+UUID.randomUUID()+".log"),child.output());
        }
    }
    private void assertCold(Path java, WatchedApp child, String expected) throws Exception {
        Path coldLog = dir.resolve("cold-" + expected.replace('/', '-') + ".log");
        Process cold = new ProcessBuilder(java.toString(), "-cp", child.classesDir().toString(), "app.App", "cold")
                .redirectErrorStream(true).redirectOutput(coldLog.toFile()).start();
        try {
            org.junit.jupiter.api.Assertions.assertTrue(cold.waitFor(20, TimeUnit.SECONDS));
            org.junit.jupiter.api.Assertions.assertEquals(0, cold.exitValue(), () -> {
                try { return Files.readString(coldLog); } catch (IOException e) { return e.toString(); }
            });
            org.junit.jupiter.api.Assertions.assertTrue(Files.readString(coldLog).contains("COLD=" + expected));
        } finally { if (cold.isAlive()) cold.destroyForcibly(); }
    }
    private static final String APP="""
            package app;import java.nio.file.*;
            public class App {
                public static void main(String[]args)throws Exception {
                    if (args.length > 0 && args[0].equals("cold")) {
                        System.out.println("COLD=" + P.version() + "/" + Q.version() + "/"
                                + P.class.getRecordComponents().length + "/" + Q.class.getRecordComponents().length);
                        return;
                    }
                    Path dir=Path.of(System.getProperty("probe.dir"));while(!Files.exists(dir.resolve("load")))Thread.sleep(10);
                    P heldP=new P(7);Q heldQ=new Q(9);System.out.println("MULTI_BODY_READY");System.out.flush();
                    while(!Files.exists(dir.resolve("admitted")))Thread.sleep(10);
                    if(P.version()!=1||Q.version()!=1||P.class.getRecordComponents().length!=2||Q.class.getRecordComponents().length!=2)throw new AssertionError("prior record admissions");
                    var heldMethod=P.class.getDeclaredMethod("version");
                    var heldComponent=Q.class.getRecordComponents()[1].getAccessor();
                    System.out.println("MULTI_BODY_ADMITTED");System.out.flush();while(!Files.exists(dir.resolve("observe")))Thread.sleep(10);
                    int errors=0;if(P.version()!=2||Q.version()!=2)errors++;if(P.class.getRecordComponents().length!=2||Q.class.getRecordComponents().length!=2)errors++;
                    if(heldP.a()!=7||heldQ.a()!=9||!heldMethod.invoke(null).equals(2)||heldComponent.invoke(heldQ)!=null)errors++;
                    System.out.println("MULTI_BODY_DONE|errors="+errors+"|runtime="+Runtime.version()+" unsafeDeny="+Boolean.getBoolean("reclazz.record.unsafe.deny"));System.out.flush();
                    while(!Files.exists(dir.resolve("mixed")))Thread.sleep(10);
                    System.out.println("MIXED="+P.version()+"/"+Q.version()+"/"+P.class.getRecordComponents().length+"/"+Q.class.getRecordComponents().length);System.out.flush();
                    while(!Files.exists(dir.resolve("rejected")))Thread.sleep(10);
                    System.out.println("KEPT="+P.version()+"/"+Q.version()+"/"+P.class.getRecordComponents().length+"/"+Q.class.getRecordComponents().length);System.out.flush();
                    for(;;)Thread.sleep(100);
                }
            }
            """;
}
