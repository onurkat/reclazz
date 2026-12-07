package com.onurkat.reclazz.inttest.tests

import com.fasterxml.jackson.databind.JsonNode
import com.onurkat.reclazz.inttest.client.AgentEvent
import com.onurkat.reclazz.inttest.client.AgentEventClient
import com.onurkat.reclazz.inttest.config.TestConfig
import com.onurkat.reclazz.inttest.http.HttpVerifier
import com.onurkat.reclazz.inttest.report.TestResult
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

internal const val newItemTypeName = "New item type attempt (outer recovery required)"
internal fun requireNewTypeAbsent(f:JsonNode) {
    check(f.path("tenant").asText()=="master" && f.path("jvmStart").asLong()>0 && f.path("collisions").asLong(-1)==0L &&
        f.path("present").isBoolean && !f["present"].asBoolean() &&
        f.path("modelResourcePresent").isBoolean && !f["modelResourcePresent"].asBoolean() &&
        f.path("jaloResourcePresent").isBoolean && !f["jaloResourcePresent"].asBoolean() &&
        f.path("matchingTables").isArray && f["matchingTables"].isEmpty) {"New-type baseline collision/class/table: $f"}
}
internal fun requireNewType(f:JsonNode, start:Long) {
    check(f.path("tenant").asText()=="master" && f.path("jvmStart").asLong()==start && f.path("collisions").asLong(-1)==0L &&
        f.path("present").asBoolean() && f.path("modelLoaded").asBoolean() && f.path("jaloLoaded").asBoolean() &&
        f.path("typeCode").asInt()==31992 && f.path("table").asText().equals("ReclazzAddedTypeProbes",true) &&
        f.path("matchingTables").isArray && f["matchingTables"].size()==1 && f["matchingTables"][0].asText().equals("ReclazzAddedTypeProbes",true) &&
        f.path("modelClass").asText()=="com.onurkat.reclazztest.model.ReclazzAddedTypeProbeModel" &&
        f.path("jaloClass").asText()=="com.onurkat.reclazztest.jalo.ReclazzAddedTypeProbe" && f.path("modelLoader").asText().isNotBlank()) {"Native new type/Model/Jalo missing or JVM changed: $f"}
}
internal fun requireNewTypeRoundtrip(first:JsonNode, second:JsonNode, nonce:String, start:Long) {
    for(f in listOf(first,second)) {
        requireNewType(f,start)
        check(f.path("nonce").asText()==nonce && f.path("value").asText()=="new-type-v1" && f.path("differentInstance").asBoolean() &&
            f.path("pk").asText().matches(Regex("[0-9]+"))) {"Typed detached round trip failed: $f"}
    }
    check(first["pk"]==second["pk"] && second.path("databaseValue").asText()=="new-type-v1") {"Independent committed DB read failed: $second"}
}
internal fun newTypeReceipt(events:List<AgentEvent>, after:Long):Boolean {
    val seen=events.filter {it.sequence>after}
    check(seen.none{it.level=="ERROR"}) {"New-type pipeline error: $seen"}
    resourceFailure(seen,listOf("Codegen","items.xml","Update Running System")){false}?.let{error(it)}
    val changed=seen.firstOrNull{it.level=="INFO" && it.message=="Items XML changed: reclazztest-items.xml [reclazztest]"} ?: return false
    val compiled=seen.firstOrNull{it.sequence>changed.sequence && it.level=="OK" && it.message.startsWith("Codegen regen+compile done for reclazztest, model classes ready (")} ?: return false
    return seen.any{it.sequence>compiled.sequence && it.level=="OK" && it.message.startsWith("items.xml changed, ran Update Running System (schema only); the new attributes and enum values are live. No restart, no HAC click.")}
}
/** Java saved with the new type that uses its generated model directly; it compiles only after codegen. */
internal const val MODEL_USER = """package com.onurkat.reclazztest.batch;

import com.onurkat.reclazztest.model.ReclazzAddedTypeProbeModel;

public final class ReplayAddedTypeUser {
    private ReplayAddedTypeUser() { }
    public static String describe() { return ReclazzAddedTypeProbeModel._TYPECODE + ":" + ReclazzAddedTypeProbeModel.VALUE; }
}
"""

/** A DAO for the new type, its bean in spring.xml and an ImpEx row of the type: saved with items.xml in one change. */
internal const val TYPE_DAO = """package com.onurkat.reclazztest.batch;

import com.onurkat.reclazztest.model.ReclazzAddedTypeProbeModel;

public class ReplayAddedTypeDao {
    private de.hybris.platform.servicelayer.search.FlexibleSearchService flexibleSearchService;
    public void setFlexibleSearchService(de.hybris.platform.servicelayer.search.FlexibleSearchService service) { flexibleSearchService = service; }
    public int count() {
        return flexibleSearchService.search("SELECT {pk} FROM {" + ReclazzAddedTypeProbeModel._TYPECODE + "}").getTotalCount();
    }
}
"""
internal const val TYPE_DAO_BEAN = """    <bean id="replayAddedTypeDao" class="com.onurkat.reclazztest.batch.ReplayAddedTypeDao">
        <property name="flexibleSearchService" ref="flexibleSearchService"/>
    </bean>
"""
internal const val TYPE_ROWS = "INSERT_UPDATE ReclazzAddedTypeProbe;nonce[unique=true];value\n;replay-impex;from-impex\n"
internal const val TYPE_DAO_CALL = """def ctx=de.hybris.platform.core.Registry.applicationContext
def rows=ctx.getBean('flexibleSearchService').search("SELECT {pk} FROM {ReclazzAddedTypeProbe} WHERE {nonce}='replay-impex'").result
return ctx.getBean('replayAddedTypeDao').count()+'|'+(rows ? ctx.getBean('modelService').getAttributeValue(rows[0],'value') : 'none')"""

internal const val MODEL_USER_CALL = """def loader=de.hybris.platform.core.Registry.applicationContext.classLoader
def user=Class.forName('com.onurkat.reclazztest.batch.ReplayAddedTypeUser',true,loader)
def model=Class.forName('com.onurkat.reclazztest.model.ReclazzAddedTypeProbeModel',false,loader)
return user.getMethod('describe').invoke(null)+'|'+user.classLoader.loadClass(model.name).is(model)"""

/**
 * The new type and its schema are live, and the Java that uses its model was compiled after the
 * models were generated: held while they were missing, or saved after them. A compile failure
 * of that source before codegen is expected; any error after it is not.
 */
internal fun modelUserReceipt(events:List<AgentEvent>, after:Long):Boolean {
    val seen=events.filter{it.sequence>after}
    resourceFailure(seen,listOf("Codegen","items.xml","Update Running System")){false}?.let{error(it)}
    val changed=seen.firstOrNull{it.level=="INFO" && it.message=="Items XML changed: reclazztest-items.xml [reclazztest]"} ?: return false
    val compiled=seen.firstOrNull{it.sequence>changed.sequence && it.level=="OK" && it.message.startsWith("Codegen regen+compile done for reclazztest, model classes ready (")} ?: return false
    check(seen.none{it.sequence>compiled.sequence && it.level=="ERROR"}) {"Error after codegen: ${seen.filter{it.sequence>compiled.sequence && it.level=="ERROR"}}"}
    // Before codegen, what the save brings ahead of the type may fail: its Java does not compile yet,
    // and its ImpEx row names a type that does not exist yet. Both are tried again after codegen.
    check(seen.none{it.level=="ERROR" && !it.message.startsWith("Compilation failed") && !it.message.contains("ReplayAddedTypeUser")
            && !it.message.contains("ReplayAddedTypeDao") && !it.message.contains("ReclazzAddedTypeProbeModel")
            && !it.message.contains("replay-added-type.impex")}) {
        "Unexpected error: ${seen.filter{it.level=="ERROR"}}"}
    val schema=seen.any{it.sequence>compiled.sequence && it.level=="OK" && it.message.startsWith("items.xml changed, ran Update Running System (schema only); the new attributes and enum values are live. No restart, no HAC click.")}
    val user=seen.any{it.sequence>compiled.sequence && it.level=="COMPILE" && it.message.startsWith("Compiled ReplayAddedTypeUser.java")}
        || seen.any{it.sequence>compiled.sequence && it.message.startsWith("Compiled ") && it.message.contains("ReplayAddedTypeUser")}
    return schema && user
}

internal fun addNewItemType(xml:String):String {
    check(xml.countSubstring("    </itemtypes>")==1 && "ReclazzAddedTypeProbe" !in xml && "typecode=\"31991\"" in xml) {"Foreign items baseline"}
    return xml.replace("    </itemtypes>","""        <itemtype code="ReclazzAddedTypeProbe" extends="GenericItem" autocreate="true" generate="true">
            <deployment table="ReclazzAddedTypeProbes" typecode="31992"/>
            <attributes>
                <attribute qualifier="nonce" type="java.lang.String">
                    <modifiers read="true" write="true" optional="false" unique="true"/>
                    <persistence type="property"/>
                </attribute>
                <attribute qualifier="value" type="java.lang.String">
                    <modifiers read="true" write="true" optional="true"/>
                    <persistence type="property"/>
                </attribute>
            </attributes>
        </itemtype>
    </itemtypes>""")
}
private fun String.countSubstring(value:String)=windowed(value.length).count{it==value}

/** The outer driver restores the full stopped installation; never undo schema live. */
class NewItemTypeLiveTest(private val c:TestConfig, private val a:AgentEventClient, private val h:HttpVerifier):BatchLiveTest(newItemTypeName,c,a,h) {
    private var start=0L
    private fun preflight():String? {
        ItemsSchemaLiveTest(c,a,h).preflight()?.let{return it}
        val recovery=Path.of(System.getenv("RECLAZZ_ITEMS_RECOVERY"))
        val state=batchJson.readTree(Files.readString(recovery.resolve("state.json")))
        check(state.path("mode").asText()=="new-item-type" && state.path("fullSnapshotVerified").asBoolean()) {"Full new-type recovery manifest required"}
        val facts=json(get("$endpoint/items/new-type/facts")); requireNewTypeAbsent(facts); start=facts["jvmStart"].asLong()
        // Causal negative: the positive oracle must reject the unchanged baseline.
        check(runCatching{requireNewType(facts,start)}.isFailure)
        return null
    }
    override fun run():TestResult=runGatedProfile(name,::preflight,::scenario)
    override fun scenario() {
        val before=json(get("$endpoint/items/facts"));val health=json(get("$endpoint/items/health"))
        val deadline=System.nanoTime()+TimeUnit.MINUTES.toNanos(10)
        fun left()=TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime()).also{check(it>0){"New-type attempt deadline"}}
        val path=Path.of(config.extPath,"resources/reclazztest-items.xml")
        val items=addNewItemType(original("resources/reclazztest-items.xml").toString(Charsets.UTF_8)).toByteArray()
        val mark=agentClient.cursor()
        // Optionally the same save also brings Java that uses the generated model, written first or after.
        val order=System.getenv("RECLAZZ_ITEMS_JAVA_ORDER")
        if(order==null) {
            check(writeChanged(path,items))
            while(!newTypeReceipt(agentClient.getEvents(),mark)){left();Thread.sleep(50)}
        } else {
            check(order=="java-first" || order=="items-first") {"Unknown Java order $order"}
            // The whole change: items.xml, Java using its model, a DAO and its spring.xml bean, and an ImpEx row of
            // the type. items-first writes them in that order; java-first in the reverse, so the ImpEx row and the
            // bean arrive before the type and the classes they need.
            val java=Path.of(config.extPath,"src/com/onurkat/reclazztest/batch/ReplayAddedTypeUser.java")
            val dao=Path.of(config.extPath,"src/com/onurkat/reclazztest/batch/ReplayAddedTypeDao.java")
            val spring=Path.of(config.extPath,"resources/reclazztest-spring.xml")
            val impex=Path.of(config.extPath,"resources/impex/replay-added-type.impex")
            for(added in listOf(java,dao,impex)) check(!Files.exists(added)) {"Replay source already present: $added"}
            val springBefore=Files.readAllBytes(spring)
            val springText=springBefore.toString(Charsets.UTF_8)
            check(springText.countSubstring("</beans>")==1 && "replayAddedTypeDao" !in springText) {"Foreign spring.xml baseline"}
            val steps=listOf<Triple<Path,ByteArray,(String)->Boolean>>(
                Triple(path,items) {m->m=="Items XML changed: reclazztest-items.xml [reclazztest]"},
                Triple(java,MODEL_USER.toByteArray()) {m->m.contains("ReplayAddedTypeUser")},
                Triple(dao,TYPE_DAO.toByteArray()) {m->m.contains("ReplayAddedTypeDao")},
                Triple(spring,springText.replace("</beans>",TYPE_DAO_BEAN+"</beans>").toByteArray()) {m->m.contains("reclazztest-spring.xml")},
                Triple(impex,TYPE_ROWS.toByteArray()) {m->m.contains("replay-added-type.impex")})
            try {
                for((file,bytes,reacted) in if(order=="items-first") steps else steps.reversed()) {
                    val step=agentClient.cursor()
                    check(writeChanged(file,bytes))
                    while(agentClient.getEvents().none{it.sequence>step && reacted(it.message)}){left();Thread.sleep(50)}
                }
                while(!modelUserReceipt(agentClient.getEvents(),mark)){left();Thread.sleep(50)}
                // The running JVM calls it, and it links to the model class the platform loaded.
                val home=Path.of(System.getenv("RECLAZZ_TEST_HYBRIS_HOME") ?: error("RECLAZZ_TEST_HYBRIS_HOME required"))
                val hac=com.onurkat.reclazz.inttest.http.HacClient(config.baseUrl,home)
                val answer=hac.groovy(MODEL_USER_CALL)
                check(answer=="ReclazzAddedTypeProbe:value|true") {"Model user in the running JVM: $answer"}
                // The bean and the row, whatever order they came in: none of the change may be left behind.
                var rows=""
                while(true) {
                    rows=runCatching{hac.groovy(TYPE_DAO_CALL)}.getOrElse{"unavailable: ${it.message}"}
                    if(rows=="1|from-impex") break
                    if(TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime())<5_000) error("DAO bean and ImpEx row of the new type: $rows")
                    Thread.sleep(500)
                }
                val restarts=agentClient.getEvents().filter{it.sequence>mark && (it.message.contains("Restart required") || it.message.contains("restart required"))}
                check(restarts.isEmpty()) {"Restart notes for the change: $restarts"}
                println("    Items, Java using the model, DAO bean and ImpEx row, saved $order: $answer; $rows")
            } finally {
                Files.deleteIfExists(java); Files.deleteIfExists(dao); Files.deleteIfExists(impex)
                Files.write(spring,springBefore)
            }
        }
        requireNewType(json(httpVerifier.get("$endpoint/items/new-type/facts",emptyMap(),left())),start)
        val nonce="reclazz-c33a-"+UUID.randomUUID()
        val first=json(httpVerifier.post("$endpoint/items/new-type/roundtrip",mapOf("nonce" to nonce),left()))
        val second=json(httpVerifier.get("$endpoint/items/new-type/roundtrip",mapOf("nonce" to nonce,"pk" to first.path("pk").asText()),left()))
        requireNewTypeRoundtrip(first,second,nonce,start)
        check(before==json(get("$endpoint/items/facts")) && health==json(get("$endpoint/items/health"))) {"Existing type/control changed"}
        check(System.getenv("RECLAZZ_ITEMS_INJECT_FAILURE")!="true") {"Injected items failure after persisted write; outer recovery required"}
        println("    Native generated Model/Jalo, same JVM, detached typed accessors and committed JDBC: $first; $second")
    }
}
