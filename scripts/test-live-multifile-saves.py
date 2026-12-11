#!/usr/bin/env python3
"""Replay real multi-file saves on a running local SAP Commerce server with the Reclazz agent.

Most SAP Commerce commits that change a Spring XML file change Java in the same commit, and
the agent may see either file first. Each shape below is a save of several files; it is
replayed in both orders, forced by waiting for the agent to finish the first file before the
second is written. The result is read back through HAC, and every restart note the save
produced fails the shape unless the shape lists it as a known limit with its reason.

Uses the reclazztest extension of the local installation (RECLAZZ_SAP_HOME or
~/Projects/reclazz-sap/hybris) and restores every file it touches. Never restarts the server.
"""
import argparse, http.cookiejar, json, os, re, ssl, sys, time, urllib.parse, urllib.request, urllib.error
from pathlib import Path
from xml.etree import ElementTree

parser = argparse.ArgumentParser()
parser.add_argument('--hybris', type=Path, default=Path(os.environ.get('RECLAZZ_SAP_HOME', Path.home() / 'Projects/reclazz-sap/hybris')))
parser.add_argument('--base', default='https://localhost:9102')
parser.add_argument('--only', help='run shapes whose name contains this text')
parser.add_argument('--order', choices=('forward', 'reverse'), help='run one processing order')
parser.add_argument('--enum-type', choices=('ReclazzReplayStaticStatus', 'ArticleApprovalStatus', 'ReclazzReplayDynamicStatus'),
                    default='ReclazzReplayStaticStatus', help='native enum exercised by scenario M')
args = parser.parse_args()

HOME = args.hybris
EXT = (HOME / 'bin/custom/reclazztest').resolve()
XML = EXT / 'resources/reclazztest-spring.xml'
SRC = EXT / 'src/com/onurkat/reclazztest/batch'
TLS = ssl.create_default_context(); TLS.check_hostname = False; TLS.verify_mode = ssl.CERT_NONE

def log_file():
    logs = sorted((HOME / 'log/tomcat').glob('console-*.log'), key=lambda p: p.stat().st_mtime)
    if not logs: sys.exit('no SAP Commerce console log found')
    return logs[-1]

def agent_lines():
    return [l for l in log_file().read_text(errors='replace').splitlines() if '[Reclazz]' in l]

def wait(predicate, timeout, what):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if predicate(): return
        time.sleep(0.5)
    raise AssertionError('timed out waiting for ' + what)

def since(mark): return agent_lines()[mark:]

def settle(mark, quiet=4.0, timeout=90):
    """Waits until the agent has logged something after mark and then nothing for `quiet` seconds."""
    wait(lambda: len(since(mark)) > 0, timeout, 'the agent to react')
    last, stable = len(agent_lines()), time.time()
    deadline = time.time() + timeout
    while time.time() < deadline:
        time.sleep(0.5)
        now = len(agent_lines())
        if now != last: last, stable = now, time.time()
        elif time.time() - stable >= quiet: return
    raise AssertionError('the agent did not settle')

_opener = None
def hac(script, commit=False):
    global _opener
    if _opener is None:
        props = (HOME / 'config/local.properties').read_text()
        password = next(l.split('=', 1)[1].strip() for l in props.splitlines() if l.startswith('initialpassword.admin='))
        _opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()), urllib.request.HTTPSHandler(context=TLS))
        page = _opener.open(args.base + '/hac/login', timeout=20).read().decode()
        token = re.search(r'name="_csrf" value="([^"]+)"', page).group(1)
        try: _opener.open(args.base + '/j_spring_security_check', urllib.parse.urlencode({'j_username': 'admin', 'j_password': password, '_csrf': token}).encode(), timeout=20).read()
        except urllib.error.HTTPError as e:
            if e.code != 404: raise
    page = _opener.open(args.base + '/console/scripting', timeout=20).read().decode()
    token = re.search(r'name="_csrf" content="([^"]+)"', page).group(1)
    request = urllib.request.Request(args.base + '/console/scripting/execute', data=urllib.parse.urlencode({'script': script, 'scriptType': 'groovy', 'commit': 'true' if commit else 'false'}).encode(),
                                     headers={'X-CSRF-TOKEN': token, 'Accept': 'application/json'})
    result = json.load(_opener.open(request, timeout=60))
    if result.get('stacktraceText'): raise AssertionError('HAC script failed: ' + result['stacktraceText'][:600])
    return str(result['executionResult'])

BEAN = "de.hybris.platform.core.Registry.applicationContext.getBean('%s')"
CONTEXTS = "Class.forName('com.onurkat.reclazz.platform.ApplicationContextHolder', true, ClassLoader.systemClassLoader).getMethod('getAllContexts').invoke(null)"
# A bean of a web context (controllers), found by the context that defines it.
def web_bean(name):
    return "(" + CONTEXTS + ".find { it.containsBeanDefinition('" + name + "') }.getBean('" + name + "'))"
# A field without a getter, read through reflection along the class hierarchy.
def field(target, name):
    return ("({ o -> def c = o.getClass(); while (c != null) { try { def f = c.getDeclaredField('" + name + "'); f.accessible = true; return f.get(o) }"
            " catch (NoSuchFieldException e) { c = c.superclass } }; throw new NoSuchFieldException('" + name + "') }(" + target + "))")
# Groovy keeps the members it first saw of a class; Spring's BeanWrapper sees what a reload added.
def prop(bean, name):
    return "new org.springframework.beans.BeanWrapperImpl(" + BEAN % bean + ").getPropertyValue('" + name + "')"

LEDGER = "Class.forName('com.onurkat.reclazz.ui.RestartLedger', true, ClassLoader.systemClassLoader)"
def ledger_clear(): hac(LEDGER + ".getMethod('clear').invoke(null); return 'ok'")
def ledger_open():
    """Restart notes still open: what the developer is told to restart for once the save settled."""
    lines = hac("return " + LEDGER + ".getMethod('digest').invoke(null).join('\\n')").splitlines()
    return [l.strip() for l in lines if l.startswith('  ')]

def java_ack(name):
    return lambda line: ('Compiled ' + name + '.java') in line or ('New class detected' in line and name in line)

def java_reacted(name):
    """Compiled, or held by a compile failure that names it: a source saved before what it needs reacts without compiling."""
    return lambda line: ('Compiled ' + name + '.java') in line or (name + '.java') in line or ('New class detected' in line and name in line)

BEANS_XML = EXT / 'resources/reclazztest-beans.xml'
def beans_ack(line):
    return BEANS_XML.name in line

def codegen_idle(mark):
    """Every codegen run started since mark has finished (done or failed)."""
    lines = since(mark)
    # A queued save belongs to the run already in flight.
    started = sum(1 for line in lines
                  if ('[INFO] Beans XML changed: ' in line or '[INFO] Items XML changed: ' in line)
                  and 'ant still running' not in line)
    finished = sum(1 for l in lines if 'Codegen regen+compile done for' in l or 'Codegen regen FAILED' in l or 'Codegen output failed' in l)
    return started > 0 and finished >= started

def finish(mark, codegen):
    """Waits for the agent to finish what the writes since mark started; codegen runs are waited for explicitly."""
    if codegen:
        wait(lambda: codegen_idle(mark), 400, 'codegen to finish')
        settle(mark, quiet=8, timeout=400)
        # A pending save may have queued another run after the quiet period began.
        wait(lambda: codegen_idle(mark), 400, 'codegen to finish')
    else:
        settle(mark)

def xml_ack(line):
    return 'Spring XML reclazztest-spring.xml' in line

def xml_ack_for(name):
    return lambda line: ('Spring XML ' + name) in line

# ─── Shapes ───────────────────────────────────────────────────────────────────

def insert_before(text, anchor, addition):
    if anchor not in text: raise AssertionError('anchor not found: ' + anchor)
    return text.replace(anchor, addition + anchor, 1)

SERVICE = SRC / 'ProbeOccErrorService.java'
SERVICE_BEAN = '<bean id="reclazzProbeOccErrorService" class="com.onurkat.reclazztest.batch.ProbeOccErrorService"/>'

def shape_setter_value():
    java = insert_before(SERVICE.read_text(), '    public void fail() {',
        '    private String replayGreeting = "unset";\n    public void setReplayGreeting(String v) { replayGreeting = v; }\n    public String getReplayGreeting() { return replayGreeting; }\n\n')
    xml = XML.read_text().replace(SERVICE_BEAN, SERVICE_BEAN[:-2] + '><property name="replayGreeting" value="hello"/></bean>', 1)
    return [(SERVICE, java, java_ack('ProbeOccErrorService')), (XML, xml, xml_ack)], \
        "return " + prop('reclazzProbeOccErrorService', 'replayGreeting'), 'hello', []

def shape_setter_ref():
    java = insert_before(SERVICE.read_text(), '    public void fail() {',
        '    private Object replayDao;\n    public void setReplayDao(Object v) { replayDao = v; }\n    public Object getReplayDao() { return replayDao; }\n\n')
    xml = XML.read_text().replace(SERVICE_BEAN, SERVICE_BEAN[:-2] + '><property name="replayDao" ref="reclazzProbeQueryDao"/></bean>', 1)
    return [(SERVICE, java, java_ack('ProbeOccErrorService')), (XML, xml, xml_ack)], \
        "return " + prop('reclazzProbeOccErrorService', 'replayDao') + ".is(" + BEAN % 'reclazzProbeQueryDao' + ")", 'true', []

NEW_POPULATOR = SRC / 'ReplayPopulator.java'
def shape_new_populator_in_converter():
    java = ('package com.onurkat.reclazztest.batch;\n\n'
            'public class ReplayPopulator implements de.hybris.platform.converters.Populator<de.hybris.platform.core.model.product.ProductModel, de.hybris.platform.commercefacades.product.data.ProductData> {\n'
            '    @Override public void populate(de.hybris.platform.core.model.product.ProductModel source, de.hybris.platform.commercefacades.product.data.ProductData target) { target.setDescription("replay"); }\n}\n')
    xml = XML.read_text()
    xml = xml.replace('<property name="populators"><list><ref bean="productBasicPopulator"/></list></property>',
                      '<property name="populators"><list><ref bean="productBasicPopulator"/><ref bean="replayPopulator"/></list></property>', 1)
    xml = insert_before(xml, '</beans>', '    <bean id="replayPopulator" class="com.onurkat.reclazztest.batch.ReplayPopulator"/>\n')
    return [(NEW_POPULATOR, java, java_ack('ReplayPopulator')), (XML, xml, xml_ack)], \
        "return " + BEAN % 'reclazzProbeFacadeProductConverter' + ".populators*.class*.simpleName.toString()", '[ProductBasicPopulator, ReplayPopulator]', []

NEW_SUBCLASS = SRC / 'ReplayErrorService.java'
def shape_class_swap_to_new_subclass():
    java = 'package com.onurkat.reclazztest.batch;\n\npublic class ReplayErrorService extends ProbeOccErrorService { }\n'
    xml = XML.read_text().replace(SERVICE_BEAN, SERVICE_BEAN.replace('class="com.onurkat.reclazztest.batch.ProbeOccErrorService"',
                                                                      'class="com.onurkat.reclazztest.batch.ReplayErrorService"'), 1)
    return [(NEW_SUBCLASS, java, java_ack('ReplayErrorService')), (XML, xml, xml_ack)], \
        "return " + BEAN % 'reclazzProbeOccErrorService' + ".class.simpleName", 'ReplayErrorService', []

FACADE_SERVICE = SRC / 'ProbeFacadeProductService.java'
def shape_property_removal_on_a_web_held_facade():
    xml = XML.read_text()
    removed = '        <property name="productService" ref="reclazzProbeFacadeProductService"/>\n'
    if removed not in xml: raise AssertionError('facade productService property not found')
    xml = xml.replace(removed, '', 1)
    java = FACADE_SERVICE.read_text()
    java = java[:java.rindex('}')] + '    public String replayMarker() { return "replay"; }\n}\n'
    held = field(web_bean('facadeChainProbeController'), 'target')
    check = ("def facade = " + BEAN % 'reclazzProbeProductFacade' + "; return [" + held + ".is(facade), "
             + field('facade', 'productService') + ".is(" + BEAN % 'productService' + ")].toString()")
    return [(FACADE_SERVICE, java, java_ack('ProbeFacadeProductService')), (XML, xml, xml_ack)], check, '[true, true]', []

def shape_populator_removed_from_a_converter():
    xml = XML.read_text()
    before = '<property name="populators"><list><ref bean="productBasicPopulator"/></list></property>'
    if before not in xml: raise AssertionError('converter populators not found')
    xml = xml.replace(before, '<property name="populators"><list/></property>', 1)
    return [(XML, xml, xml_ack)], "return " + BEAN % 'reclazzProbeFacadeProductConverter' + ".populators.size()", '0', []

DAO = SRC / 'ProbeQueryDao.java'
DAO_BEAN = '<bean id="reclazzProbeQueryDao" class="com.onurkat.reclazztest.batch.ProbeQueryDao">\n        <constructor-arg ref="flexibleSearchService"/>\n'
DAO_CTOR = ('    public ProbeQueryDao(FlexibleSearchService searchService) {\n'
            '        this.searchService = searchService;\n    }\n')
def shape_new_constructor_argument():
    java = DAO.read_text()
    if DAO_CTOR not in java: raise AssertionError('DAO constructor not found')
    java = java.replace(DAO_CTOR,
        '    public ProbeQueryDao(FlexibleSearchService searchService) {\n        this(searchService, "unset");\n    }\n\n'
        '    private final String replayLabel;\n'
        '    public ProbeQueryDao(FlexibleSearchService searchService, String replayLabel) {\n'
        '        this.searchService = searchService;\n        this.replayLabel = replayLabel;\n    }\n'
        '    public String getReplayLabel() { return replayLabel; }\n', 1)
    xml = XML.read_text()
    if DAO_BEAN not in xml: raise AssertionError('DAO bean not found')
    xml = xml.replace(DAO_BEAN, DAO_BEAN + '        <constructor-arg value="replay"/>\n', 1)
    return [(DAO, java, java_ack('ProbeQueryDao')), (XML, xml, xml_ack)], "return " + prop('reclazzProbeQueryDao', 'replayLabel'), 'replay', []

DAO_CONTROLLER = EXT / 'web/src/com/onurkat/reclazztest/controllers/DaoProbeController.java'
def shape_new_resource_field_and_its_bean():
    java = DAO_CONTROLLER.read_text()
    anchor = '    @Autowired private ModelService modelService;\n'
    if anchor not in java: raise AssertionError('controller field not found')
    java = java.replace(anchor, anchor + '    @jakarta.annotation.Resource(name = "replayCounter") private java.util.concurrent.atomic.AtomicInteger replayCounter;\n', 1)
    xml = insert_before(XML.read_text(), '</beans>', '    <bean id="replayCounter" class="java.util.concurrent.atomic.AtomicInteger"><constructor-arg value="42"/></bean>\n')
    check = ("def held = " + field(web_bean('daoProbeController'), 'replayCounter') + "; return [held?.get(), held.is(" + BEAN % 'replayCounter' + ")].toString()")
    return [(DAO_CONTROLLER, java, java_ack('DaoProbeController')), (XML, xml, xml_ack)], check, '[42, true]', []

INFRA = EXT / 'resources/reclazztest-batch-infrastructure-spring.xml'
SCANNED = SRC / 'ReplayScannedPopulator.java'
def shape_new_scanned_populator_in_a_converter():
    java = ('package com.onurkat.reclazztest.batch;\n\n'
            '@org.springframework.stereotype.Component("replayScannedPopulator")\n'
            'public class ReplayScannedPopulator implements de.hybris.platform.converters.Populator<String, com.onurkat.reclazztest.data.ReclazzProbeData> {\n'
            '    @Override public void populate(String source, com.onurkat.reclazztest.data.ReclazzProbeData target) { target.setCode("replay-scanned"); }\n}\n')
    xml = INFRA.read_text()
    before = '<list><ref bean="reclazzProbePopulator"/></list>'
    if before not in xml: raise AssertionError('probe converter list not found')
    xml = xml.replace(before, '<list><ref bean="reclazzProbePopulator"/><ref bean="replayScannedPopulator"/></list>', 1)
    converter = BEAN % 'reclazzProbeConverter'
    check = ("def held = " + field(web_bean('reclazzPopulatorOccController'), 'converter') + "; return [" + converter + ".convert('x').code, held.is(" + converter + ")].toString()")
    return [(SCANNED, java, java_ack('ReplayScannedPopulator')), (INFRA, xml, xml_ack_for(INFRA.name))], check, '[replay-scanned, true]', []

PROBE = SRC / 'XmlProbe.java'
TEMPLATE = ('    <bean id="replayTemplate" abstract="true" class="com.onurkat.reclazztest.batch.XmlProbe"><property name="value" value="t1"/></bean>\n'
            '    <bean id="replayTemplated" parent="replayTemplate"/>\n')
def shape_template_value_its_child_takes():
    with_template = insert_before(XML.read_text(), '</beans>', TEMPLATE)
    edited = with_template.replace('<property name="value" value="t1"/>', '<property name="value" value="t2"/>', 1)
    java = PROBE.read_text()
    java = java[:java.rindex('}')] + '    public String replayMarker() { return "replay"; }\n}\n'
    setup = [(XML, with_template, xml_ack)]
    return [(PROBE, java, java_ack('XmlProbe')), (XML, edited, xml_ack)], \
        "return " + prop('replayTemplated', 'value'), 't2', [], setup

OCC_XML = EXT / 'resources/occ/v2/reclazztestocc/web/spring/reclazztestocc-web-spring.xml'
OCC_CONTROLLER = EXT / 'src/com/onurkat/reclazztest/occ/ReplayOccController.java'
def occ_get(path):
    request = urllib.request.Request(args.base + '/occ/v2/reclazz-fixture/' + path, headers={'Accept': 'application/json'})
    try:
        with urllib.request.urlopen(request, context=TLS, timeout=30) as response: return json.dumps(json.load(response), sort_keys=True)
    except urllib.error.HTTPError as e: return f'HTTP {e.code}'

def shape_new_occ_endpoint_and_its_field_set():
    java = ('package com.onurkat.reclazztest.occ;\n\n'
            'import com.onurkat.reclazztest.data.ReclazzProbeData;\n'
            'import com.onurkat.reclazztest.dto.ReclazzProbeWsDTO;\n\n'
            '@org.springframework.stereotype.Controller\n'
            '@de.hybris.platform.commerceservices.request.mapping.annotation.ApiVersion("v2")\n'
            '@org.springframework.web.bind.annotation.RequestMapping(value = "/{baseSiteId}/reclazzreplay")\n'
            'public class ReplayOccController {\n'
            '    @jakarta.annotation.Resource(name = "dataMapper") private de.hybris.platform.webservicescommons.mapping.DataMapper dataMapper;\n'
            '    @org.springframework.web.bind.annotation.GetMapping @org.springframework.web.bind.annotation.ResponseBody\n'
            '    public ReclazzProbeWsDTO replay() {\n'
            '        ReclazzProbeData data = new ReclazzProbeData(); data.setCode("replay"); data.setLabel("replay-label");\n'
            '        return dataMapper.map(data, ReclazzProbeWsDTO.class, "DEFAULT");\n    }\n}\n')
    xml = OCC_XML.read_text()
    before = '<entry key="DEFAULT" value="code,label"/>'
    if before not in xml: raise AssertionError('DEFAULT field set not found')
    xml = xml.replace(before, '<entry key="DEFAULT" value="code"/>', 1)
    # The existing endpoint shows the field set change; the new one shows the controller and the field set.
    check = lambda: occ_get('reclazzreplay') + ' ' + occ_get('reclazzprobe')
    return [(OCC_CONTROLLER, java, java_ack('ReplayOccController')), (OCC_XML, xml, xml_ack_for(OCC_XML.name))], \
        check, '{"code": "replay"} {"code": "v0"}', []

IMPEX = EXT / 'resources/impex/test-data.impex'
TRANSLATOR = SRC / 'ReplayTitleTranslator.java'
def impex_ack(line):
    return ('ImpEx' in line and IMPEX.name in line) and ('imported' in line or 'not imported' in line or 'had errors' in line or 'Failed' in line)

def shape_new_impex_translator_and_its_row():
    java = ('package com.onurkat.reclazztest.batch;\n\n'
            'public class ReplayTitleTranslator extends de.hybris.platform.impex.jalo.translators.AbstractValueTranslator {\n'
            '    public Object importValue(String value, de.hybris.platform.jalo.Item item) { return "translated-" + value; }\n'
            '    public String exportValue(Object value) { return String.valueOf(value); }\n}\n')
    impex = ('INSERT_UPDATE Title;code[unique=true];name[lang=en,translator=com.onurkat.reclazztest.batch.ReplayTitleTranslator]\n'
             ';reclazzTestTitle;replay\n')
    check = ("return flexibleSearchService.search(\"SELECT {pk} FROM {Title} WHERE {code}='reclazzTestTitle'\").result[0]"
             ".getName(java.util.Locale.ENGLISH)")
    return [(TRANSLATOR, java, java_ack('ReplayTitleTranslator')), (IMPEX, impex, impex_ack)], check, 'translated-replay', []

PROBE_CONVERTER = BEAN % 'reclazzProbeConverter'
ORDER = {'current': 'forward'}
def shape_dto_field_populator_and_converter():
    """A new DTO property, the populator that fills it and its place in the converter: the order in which a project adds a field to an OCC/facade DTO."""
    beans = BEANS_XML.read_text()
    anchor = '        <property name="label" type="String"/>\n    </bean>\n\n    <bean class="com.onurkat.reclazztest.dto.ReclazzProbeWsDTO">'
    if anchor not in beans: raise AssertionError('ReclazzProbeData bean not found')
    beans = beans.replace(anchor, anchor.replace('<property name="label" type="String"/>\n',
                          '<property name="label" type="String"/>\n        <property name="replayNote" type="String"/>\n', 1), 1)
    # Each order adds its own class: an undo leaves the compiled class loaded, and the other order must not find it.
    name = 'ReplayNotePopulator' + ORDER['current'].capitalize()
    java = ('package com.onurkat.reclazztest.batch;\n\n'
            'public class ' + name + ' implements de.hybris.platform.converters.Populator<String, com.onurkat.reclazztest.data.ReclazzProbeData> {\n'
            '    @Override public void populate(String source, com.onurkat.reclazztest.data.ReclazzProbeData target) { target.setReplayNote("note-" + source); }\n}\n')
    xml = INFRA.read_text()
    before = '<list><ref bean="reclazzProbePopulator"/></list>'
    if before not in xml: raise AssertionError('probe converter list not found')
    xml = xml.replace(before, '<list><ref bean="reclazzProbePopulator"/><ref bean="replayNotePopulator"/></list>', 1)
    xml = insert_before(xml, '</beans>', '    <bean id="replayNotePopulator" class="com.onurkat.reclazztest.batch.' + name + '"/>\n')
    check = "return new org.springframework.beans.BeanWrapperImpl(" + PROBE_CONVERTER + ".convert('x')).getPropertyValue('replayNote')"
    return [(BEANS_XML, beans, beans_ack), (SRC / (name + '.java'), java, java_reacted(name)), (INFRA, xml, xml_ack_for(INFRA.name))], \
        check, 'note-x', [], [], {'codegen': True}

def shape_new_dto_class_populator_and_converter():
    """A new DTO class, the populator that fills it and a new converter producing it. Removing a DTO class
    needs a restart (it stays loaded), so the undo may leave exactly that note; each order adds its own class."""
    suffix = ORDER['current'].capitalize()
    dto, populator = 'ReplayNewData' + suffix, 'ReplayNewDataPopulator' + suffix
    beans = insert_before(BEANS_XML.read_text(), '</beans>',
        '    <bean class="com.onurkat.reclazztest.data.' + dto + '">\n        <property name="code" type="String"/>\n    </bean>\n\n')
    java = ('package com.onurkat.reclazztest.batch;\n\n'
            'public class ' + populator + ' implements de.hybris.platform.converters.Populator<String, com.onurkat.reclazztest.data.' + dto + '> {\n'
            '    @Override public void populate(String source, com.onurkat.reclazztest.data.' + dto + ' target) { target.setCode("new-" + source); }\n}\n')
    xml = insert_before(INFRA.read_text(), '</beans>',
        '    <bean id="replayNewDataPopulator" class="com.onurkat.reclazztest.batch.' + populator + '"/>\n'
        '    <bean id="replayNewDataConverter" parent="abstractPopulatingConverter">\n'
        '        <property name="targetClass" value="com.onurkat.reclazztest.data.' + dto + '"/>\n'
        '        <property name="populators"><list><ref bean="replayNewDataPopulator"/></list></property>\n'
        '    </bean>\n')
    check = ("def out = " + BEAN % 'replayNewDataConverter' + ".convert('x'); return out.class.simpleName + ':' + "
             "new org.springframework.beans.BeanWrapperImpl(out).getPropertyValue('code')")
    return [(BEANS_XML, beans, beans_ack), (SRC / (populator + '.java'), java, java_reacted(populator)), (INFRA, xml, xml_ack_for(INFRA.name))], \
        check, dto + ':new-x', [], [], {'codegen': True, 'undo_known': ['DTO removed']}

def populator_source(name, body):
    return ('package com.onurkat.reclazztest.batch;\n\n'
            'public class ' + name + ' implements de.hybris.platform.converters.Populator<String, com.onurkat.reclazztest.data.ReclazzProbeData> {\n'
            '    @Override public void populate(String source, com.onurkat.reclazztest.data.ReclazzProbeData target) { ' + body + ' }\n}\n')

def shape_directive_adds_a_new_populator():
    """A new populator added to an existing converter by a modifyPopulatorList directive, the SAP Commerce way."""
    name = 'ReplayDirectivePopulator' + ORDER['current'].capitalize()
    java = populator_source(name, 'target.setLabel("directive-" + source);')
    xml = insert_before(INFRA.read_text(), '</beans>',
        '    <bean id="replayDirectivePopulator" class="com.onurkat.reclazztest.batch.' + name + '"/>\n'
        '    <bean id="replayDirective" parent="modifyPopulatorList">\n'
        '        <property name="list" ref="reclazzProbeConverter"/>\n'
        '        <property name="add" ref="replayDirectivePopulator"/>\n'
        '    </bean>\n')
    return [(SRC / (name + '.java'), java, java_reacted(name)), (INFRA, xml, xml_ack_for(INFRA.name))], \
        "return " + PROBE_CONVERTER + ".convert('x').label", 'directive-x', []

GREETER = ('    <bean id="replayDefaultGreeter" class="com.onurkat.reclazztest.batch.ProbeOccErrorService"/>\n'
           '    <alias name="replayDefaultGreeter" alias="replayGreeter"/>\n')
def shape_new_subclass_takes_a_name_over_with_an_alias():
    """A project class that extends a default service and takes its name over with an alias."""
    name = 'ReplayGreeter' + ORDER['current'].capitalize()
    with_default = insert_before(XML.read_text(), '</beans>', GREETER)
    java = 'package com.onurkat.reclazztest.batch;\n\npublic class ' + name + ' extends ProbeOccErrorService { }\n'
    xml = insert_before(with_default, '</beans>',
        '    <bean id="replayProjectGreeter" class="com.onurkat.reclazztest.batch.' + name + '"/>\n'
        '    <alias name="replayProjectGreeter" alias="replayGreeter"/>\n')
    return [(SRC / (name + '.java'), java, java_reacted(name)), (XML, xml, xml_ack)], \
        "return " + BEAN % 'replayGreeter' + ".class.simpleName", name, [], [(XML, with_default, xml_ack)]

def deleted(line): return True
def shape_class_deleted_with_its_bean():
    """A class and its bean deleted in one change, after a save that added them."""
    name = 'ReplayRemovable' + ORDER['current'].capitalize()
    path = SRC / (name + '.java')
    java = 'package com.onurkat.reclazztest.batch;\n\npublic class ' + name + ' { public String marker() { return "removable"; } }\n'
    with_bean = insert_before(XML.read_text(), '</beans>', '    <bean id="replayRemovable" class="com.onurkat.reclazztest.batch.' + name + '"/>\n')
    setup = [(path, java, java_reacted(name)), (XML, with_bean, xml_ack)]
    return [(path, None, deleted), (XML, XML.read_text(), xml_ack)], \
        "return " + "de.hybris.platform.core.Registry.applicationContext.containsBean('replayRemovable')", 'false', [], setup

def shape_dto_property_removed_with_its_populator_line():
    """A DTO property removed, and the populator that filled it changed to fill something else."""
    name = 'ReplayNoteSetter' + ORDER['current'].capitalize()
    path = SRC / (name + '.java')
    beans = BEANS_XML.read_text()
    anchor = '        <property name="label" type="String"/>\n    </bean>\n\n    <bean class="com.onurkat.reclazztest.dto.ReclazzProbeWsDTO">'
    if anchor not in beans: raise AssertionError('ReclazzProbeData bean not found')
    with_note = beans.replace(anchor, anchor.replace('<property name="label" type="String"/>\n',
                              '<property name="label" type="String"/>\n        <property name="replayNote" type="String"/>\n', 1), 1)
    xml = INFRA.read_text().replace('<list><ref bean="reclazzProbePopulator"/></list>',
                                    '<list><ref bean="reclazzProbePopulator"/><ref bean="replayNoteSetter"/></list>', 1)
    xml = insert_before(xml, '</beans>', '    <bean id="replayNoteSetter" class="com.onurkat.reclazztest.batch.' + name + '"/>\n')
    setup = [(BEANS_XML, with_note, beans_ack), (path, populator_source(name, 'target.setReplayNote("note-" + source);'), java_reacted(name)),
             (INFRA, xml, xml_ack_for(INFRA.name))]
    check = ("def out = " + PROBE_CONVERTER + ".convert('x'); return '' + new org.springframework.beans.BeanWrapperImpl(out).isReadableProperty('replayNote') + ':' + out.label")
    return [(BEANS_XML, beans, beans_ack), (path, populator_source(name, 'target.setLabel("kept-" + source);'), java_reacted(name))], \
        check, 'false:kept-x', [], setup, {'codegen': True}

LOCAL = HOME / 'config/local.properties'
def props_ack(line): return 'local.properties' in line

def shape_new_value_field_and_its_key():
    """A new configuration key and the @Value field that reads it, in one change."""
    key = 'reclazz.replay.limit.' + ORDER['current']
    java = insert_before(SERVICE.read_text(), '    public void fail() {',
        '    @org.springframework.beans.factory.annotation.Value("${' + key + '}") private String replayLimit;\n'
        '    public String getReplayLimit() { return replayLimit; }\n\n')
    props = LOCAL.read_text()
    props = props + ('' if props.endswith('\n') else '\n') + key + '=7\n'
    # Direct Config consumers still see the removed key. Every note about the deleted field must clear.
    key_note = f'{LOCAL.name}: removed [{key}], still set in the running configuration'
    undo_ack = {
        LOCAL: lambda line: f'Removed from {LOCAL.name}: [{key}]' in line,
        SERVICE: lambda line: 'ProbeOccErrorService' in line and
                ('Structural reload:' in line or 'Reloaded ' in line),
    }
    return [(SERVICE, java, java_ack('ProbeOccErrorService')), (LOCAL, props, props_ack)], \
        "return " + prop('reclazzProbeOccErrorService', 'replayLimit'), '7', [], [], \
        {'undo_exact': key_note, 'undo_ack': undo_ack}

JOB_IMPEX = EXT / 'resources/impex/replay-job.impex'
def shape_new_job_its_bean_and_its_impex():
    """A new job class, its bean and the ImpEx that registers it, as a cron job is added."""
    name = 'ReplayJob' + ORDER['current'].capitalize()
    bean = 'replayJob' + ORDER['current'].capitalize()
    java = ('package com.onurkat.reclazztest.batch;\n\n'
            'import de.hybris.platform.cronjob.enums.CronJobResult;\nimport de.hybris.platform.cronjob.enums.CronJobStatus;\n'
            'import de.hybris.platform.cronjob.model.CronJobModel;\nimport de.hybris.platform.servicelayer.cronjob.PerformResult;\n\n'
            'public class ' + name + ' extends de.hybris.platform.servicelayer.cronjob.AbstractJobPerformable<CronJobModel> {\n'
            '    @Override public PerformResult perform(CronJobModel cronJob) { return new PerformResult(CronJobResult.SUCCESS, CronJobStatus.FINISHED); }\n}\n')
    xml = insert_before(XML.read_text(), '</beans>',
        '    <bean id="' + bean + '" class="com.onurkat.reclazztest.batch.' + name + '" parent="abstractJobPerformable"/>\n')
    impex = 'INSERT_UPDATE ServicelayerJob;code[unique=true];springId\n;' + bean + ';' + bean + '\n'
    def impex_ack_job(line): return 'replay-job.impex' in line
    check = ("def ctx = de.hybris.platform.core.Registry.applicationContext; "
             "def rows = flexibleSearchService.search(\"SELECT {pk} FROM {ServicelayerJob} WHERE {code}='" + bean + "'\").result; "
             "return '' + ctx.containsBean('" + bean + "') + ':' + (rows ? rows[0].springId : 'none')")
    return [(SRC / (name + '.java'), java, java_reacted(name)), (XML, xml, xml_ack), (JOB_IMPEX, impex, impex_ack_job)], \
        check, 'true:' + bean, []


ITEMS = EXT / 'resources/reclazztest-items.xml'
LOCALES = EXT / 'resources/localization/reclazztest-locales_en.properties'
BO = (HOME / 'bin/custom/reclazztestbackoffice').resolve()
BO_CONFIG = BO / 'resources/reclazztestbackoffice-backoffice-config.xml'
BO_SERVICE = BO / 'backoffice/src/com/onurkat/reclazztestbackoffice/services/ReclazzProbeService.java'


def replace_once(text, old, new):
    if text.count(old) != 1:
        raise AssertionError(f'expected one fixture anchor: {old}')
    return text.replace(old, new, 1)


def bo_ack(line):
    return 'Backoffice config changed: ' + BO_CONFIG.name + ' [reclazztestbackoffice]' in line


def bo_applied(line):
    return 'Backoffice configuration reset as with F4 (' in line and ' for ' + BO_CONFIG.name + ':' in line


def spring_ack(line):
    return 'Spring XML ' + XML.name in line and any(s in line for s in
            ('reloaded:', 'waiting for referenced classes:', 'restart', 'no active owner'))


def items_ack(line):
    return 'Items XML changed: ' + ITEMS.name in line


def finish_ordered_step(mark, path):
    if path == ITEMS:
        # The model compilation receipt precedes SAP's database update. The next
        # file may depend on the new descriptor or enumeration row.
        def schema_finished():
            return any('items.xml changed, ran Update Running System (schema only)' in line or
                       'new attributes require a DB schema update' in line or
                       'Codegen regen FAILED' in line or 'Codegen output failed' in line
                       for line in since(mark))
        wait(schema_finished, 400, 'the items.xml schema result')
    settle(mark)


def locales_ack(line):
    return 'Type and enum names re-read from ' + LOCALES.name + '.' in line


def undo_acks(files):
    return {path: ack for path, _, ack in files}


def shape_impex_with_query_bean():
    # The new bean selects the imported row; a scan of an unrelated title cannot pass.
    name = 'reclazzReplayTitleQuery'
    query = "SELECT {pk} FROM {Title} WHERE {code}='reclazzTestTitle'"
    xml = insert_before(XML.read_text(), '</beans>',
        f'    <bean id="{name}" class="de.hybris.platform.servicelayer.search.FlexibleSearchQuery">\n'
        f'        <constructor-arg type="java.lang.String" value="{query}"/>\n    </bean>\n')
    label = 'Reclazz Replay Title ' + ORDER['current']
    impex = replace_once(IMPEX.read_text(), 'Reclazz Test Title v1', label)
    check = ('def rows=flexibleSearchService.search(' + BEAN % name + ').result; '
             'return rows.size() + ":" + rows.first().getName(java.util.Locale.ENGLISH)')
    files = [(XML, xml, spring_ack), (IMPEX, impex, impex_ack)]
    baseline = ("def rows=flexibleSearchService.search(\"" + query + "\").result; "
                "return !de.hybris.platform.core.Registry.applicationContext.containsBean('" + name + "') && "
                "rows.size()==1 && rows.first().getName(java.util.Locale.ENGLISH)=='Reclazz Test Title v1'")
    return files, check, '1:' + label, [], [], {'undo_ack': undo_acks(files), 'undo_check': baseline}


def shape_backoffice_java_config():
    marker = 'reclazz_replay_' + ORDER['current']
    java = replace_once(BO_SERVICE.read_text(), 'return "v1";', f'return "{marker}";')
    config = replace_once(BO_CONFIG.read_text(), 'id="reclazz_label_probe"', f'id="{marker}"')
    bean = web_bean('reclazzProbeService')
    def service_ack(line):
        return ('Reloaded com.onurkat.reclazztestbackoffice.services.ReclazzProbeService' in line
                and '(inner class)' not in line)
    files = [(BO_SERVICE, java, service_ack), (BO_CONFIG, config, bo_ack)]
    return files, 'return ' + bean + '.greeting()', marker, [], [], {
        'receipt': bo_applied, 'undo_ack': undo_acks(files), 'undo_receipt': bo_applied,
        'undo_check': 'return ' + bean + ".greeting()=='v1'"}


def shape_attribute_locales_backoffice():
    qualifier = 'dynamicLabel'
    label = 'Replay label ' + ORDER['current']
    # Change an existing descriptor so restoring items.xml can restore its flag without dropping storage.
    items = replace_once(ITEMS.read_text(), 'write="true" optional="true" search="false"',
                         'write="true" optional="false" search="false"')
    key = 'type.ReclazzSchemaProbe.dynamicLabel.name='
    locales = replace_once(LOCALES.read_text(), key + 'Dynamic label', key + label)
    tab = ('    <context type="ReclazzSchemaProbe" component="listview">\n'
           '        <list:list-view xmlns:list="http://www.hybris.com/cockpitng/component/listView">\n'
           '            <list:column qualifier="dynamicLabel"/>\n        </list:list-view>\n    </context>\n')
    config = insert_before(BO_CONFIG.read_text(), '</config>', tab)
    descriptor = "def d=typeService.getAttributeDescriptor('ReclazzSchemaProbe','" + qualifier + "'); "
    check = descriptor + "return d.optional.toString()+':'+d.getName(java.util.Locale.ENGLISH)"
    files = [(ITEMS, items, items_ack), (LOCALES, locales, locales_ack), (BO_CONFIG, config, bo_ack)]
    return files, check, 'false:' + label, [], [], {
        'codegen': True, 'receipt': bo_applied, 'undo_ack': undo_acks(files),
        'undo_receipt': bo_applied, 'undo_check': descriptor +
        "return d.optional && d.getName(java.util.Locale.ENGLISH)=='Dynamic label'"}


def shape_enum_value_and_locales():
    code = 'reclazzReplay' + ORDER['current'].capitalize()
    label = 'Replay approval ' + ORDER['current']
    enum_type = args.enum_type
    query = "SELECT {pk} FROM {" + enum_type + "} WHERE {code}='" + code + "'"
    rows = 'def rows=flexibleSearchService.search("' + query + '").result; '
    if hac(rows + 'return rows.size()') != '0':
        raise AssertionError('enum fixture code already exists: ' + code)
    items = ITEMS.read_text()
    value = f'            <value code="{code}"/>\n'
    if enum_type == 'ArticleApprovalStatus':
        extension = (f'        <enumtype code="{enum_type}" autocreate="false" generate="true" dynamic="false">\n'
                     + value + '        </enumtype>\n')
        items = insert_before(items, '    </enumtypes>', extension)
    else:
        baseline = 'firstStatic' if enum_type == 'ReclazzReplayStaticStatus' else 'firstDynamic'
        anchor = f'            <value code="{baseline}"/>\n'
        items = replace_once(items, anchor, anchor + value)
    locales = LOCALES.read_text().rstrip('\n') + f'\ntype.{enum_type}.{code}.name={label}\n'
    files = [(ITEMS, items, items_ack), (LOCALES, locales, locales_ack)]
    # The additive running-system update keeps its own EnumerationValue row on source undo.
    # The precondition established this exact, order-specific fixture code was absent.
    def restore_enum():
        hac(rows + 'rows.each { modelService.remove(it) }; return rows.size()', commit=True)
        return hac(rows + 'return rows.isEmpty()')
    check = (rows + "if (rows.size()!=1) return 'missing'; "
             f"def value=enumerationService.getEnumerationValue('{enum_type}','{code}'); "
             "return value.code + ':' + enumerationService.getEnumerationName(value,java.util.Locale.ENGLISH)")
    return files, check, code + ':' + label, [], [], {
        'codegen': True, 'undo_ack': undo_acks(files), 'undo_check': restore_enum}


def shape_new_prepare_mapping():
    name = 'ReplayPrepare' + ORDER['current'].capitalize()
    bean = 'reclazz' + name
    prefix = 'reclazz-replay-prepare-' + ORDER['current'] + '-'
    java = ('package com.onurkat.reclazztest.batch;\n'
            'import de.hybris.platform.core.model.ReclazzSchemaProbeModel;\n'
            'import de.hybris.platform.servicelayer.interceptor.InterceptorContext;\n'
            'import de.hybris.platform.servicelayer.interceptor.PrepareInterceptor;\n'
            f'public class {name} implements PrepareInterceptor<ReclazzSchemaProbeModel> {{\n'
            '    public void onPrepare(ReclazzSchemaProbeModel model, InterceptorContext context) {\n'
            f'        if (model.getNonce() != null && model.getNonce().startsWith("{prefix}"))\n'
            '            model.setNonce(model.getNonce() + "-prepared");\n    }\n}\n')
    xml = insert_before(XML.read_text(), '</beans>',
        f'    <bean id="{bean}" class="com.onurkat.reclazztest.batch.{name}"/>\n'
        f'    <bean id="{bean}Mapping" class="de.hybris.platform.servicelayer.interceptor.impl.InterceptorMapping">\n'
        f'        <property name="interceptor" ref="{bean}"/><property name="typeCode" value="ReclazzSchemaProbe"/>\n'
        '    </bean>\n')
    native = (f"def input='{prefix}'+UUID.randomUUID(); def p=modelService.create('ReclazzSchemaProbe'); "
              "p.nonce=input; try {modelService.save(p); modelService.refresh(p); return p.nonce==input ? 'unchanged' : p.nonce.substring(input.length())} "
              "finally {if(!modelService.isNew(p)) modelService.remove(p)}")
    files = [(SRC / (name + '.java'), java, java_ack(name)), (XML, xml, spring_ack)]
    return files, native, '-prepared', [], [], {
        'undo_ack': {XML: spring_ack}, 'undo_check': native, 'undo_expected': 'unchanged'}


def replay_bean_ack(line):
    # Undoing a refused registration can legitimately produce an empty XML diff.
    return spring_ack(line) or ('Spring XML ' + XML.name in line and
                                'parsed OK, no live-applicable changes detected' in line)


def shape_new_item_model_and_bean():
    suffix = ORDER['current'].capitalize()
    item = 'ReclazzReplayItem' + suffix
    name = 'ReplayItemWriter' + suffix
    bean = 'reclazz' + name
    writer = SRC / (name + '.java')
    items_source, xml_source = ITEMS.read_text(), XML.read_text()
    if writer.exists() or compiled_outputs(writer):
        raise AssertionError('replay writer file already exists: ' + name)
    if any(node.get('code') == item for node in ElementTree.fromstring(items_source).iter()):
        raise AssertionError('replay item declaration already exists: ' + item)
    writer_class = 'com.onurkat.reclazztest.batch.' + name
    if any(value in (bean, writer_class) for node in ElementTree.fromstring(xml_source).iter()
           for value in node.attrib.values()):
        raise AssertionError('replay writer declaration or reference already exists: ' + bean)

    def native_state():
        return hac(f"def bean=de.hybris.platform.core.Registry.applicationContext.containsBean('{bean}'); "
                   f"def types=flexibleSearchService.search(\"SELECT {{pk}} FROM {{ComposedType}} WHERE {{code}}='{item}'\").result; "
                   "def present=!types.isEmpty(); "
                   "if (present && types[0].superType?.code != 'ReclazzSchemaProbe') "
                   "throw new IllegalStateException('unexpected replay supertype: '+types[0].superType?.code); "
                   f"def rows=present ? flexibleSearchService.search('SELECT {{pk}} FROM {{{item}}}').result.size() : 0; "
                   "return 'bean='+bean+',type='+present+',rows='+rows")

    initial = native_state()
    if initial not in ('bean=false,type=false,rows=0', 'bean=false,type=true,rows=0'):
        raise AssertionError('dirty replay item baseline for ' + item + ': ' + initial)
    print(f'   baseline [{ORDER["current"]}] {initial}')
    # Inherit the fixture table and nonce attribute. Each order adds a distinct concrete model.
    declaration = (f'        <itemtype code="{item}" extends="ReclazzSchemaProbe" autocreate="true" '
                   'generate="false" jaloclass="de.hybris.platform.jalo.GenericItem"/>\n')
    items = insert_before(items_source, '    </itemtypes>', declaration)
    java = ('package com.onurkat.reclazztest.batch;\n'
            f'import de.hybris.platform.core.model.{item}Model;\n'
            'import de.hybris.platform.servicelayer.model.ModelService;\n'
            f'public class {name} {{\n'
            '    private ModelService modelService;\n'
            '    public void setModelService(ModelService service) { modelService = service; }\n'
            '    public String roundTrip(String nonce) {\n'
            f'        {item}Model model = modelService.create({item}Model.class);\n'
            '        model.setNonce(nonce);\n'
            '        try {\n            modelService.save(model);\n            modelService.refresh(model);\n'
            '            return modelService.getModelType(model) + ":" + model.getNonce();\n'
            '        } finally { if (!modelService.isNew(model)) modelService.remove(model); }\n    }\n}\n')
    xml = insert_before(xml_source, '</beans>',
        f'    <bean id="{bean}" class="com.onurkat.reclazztest.batch.{name}">\n'
        '        <property name="modelService" ref="modelService"/>\n    </bean>\n')
    check = ("def n='reclazz-replay-'+UUID.randomUUID(); return (" + BEAN % bean +
             f".roundTrip(n) == '{item}:'+n)")
    # SAP's running-system update retains composed types after their XML is removed.
    # The replay's bean and rows can still be removed on the running system.
    def undo():
        state = native_state()
        print(f'   undo [{ORDER["current"]}] SAP retains the composed type after XML removal: {state}')
        return state
    files = [(ITEMS, items, items_ack), (writer, java, java_reacted(name)),
             (XML, xml, replay_bean_ack)]
    return files, check, 'true', [], [], {
        'codegen': True, 'undo_ack': {ITEMS: items_ack, XML: replay_bean_ack}, 'undo_check': undo,
        'undo_expected': 'bean=false,type=true,rows=0'}


def shape_new_event_listener_and_bean():
    name = 'ReplayEventListener' + ORDER['current'].capitalize()
    bean = 'reclazz' + name
    java = ('package com.onurkat.reclazztest.batch;\n'
            'import de.hybris.platform.servicelayer.event.impl.AbstractEventListener;\n'
            f'public class {name} extends AbstractEventListener<NativeProbeEvent> {{\n'
            '    @Override protected void onEvent(NativeProbeEvent event) {\n'
            f'        if (event.getCode().startsWith("{bean}-"))\n'
            '            ExecutionProbe.record(event.getCode() + "-listener", "received");\n    }\n}\n')
    xml = insert_before(XML.read_text(), '</beans>',
        f'    <bean id="{bean}" class="com.onurkat.reclazztest.batch.{name}" parent="abstractEventListener"/>\n')
    # The existing native listener independently confirms delivery on both save and undo.
    native = ('import com.onurkat.reclazztest.batch.NativeProbeEvent\n'
              'import com.onurkat.reclazztest.batch.ExecutionProbe\n'
              f"def n='{bean}-'+UUID.randomUUID(); def k=n+'-listener'; "
              "try { eventService.publishEvent(new NativeProbeEvent(n)); "
              "return ExecutionProbe.version(n)+':'+ExecutionProbe.calls(k) } "
              "finally { ExecutionProbe.clear(n); ExecutionProbe.clear(k) }")
    files = [(SRC / (name + '.java'), java, java_ack(name)), (XML, xml, replay_bean_ack)]
    return files, native, 'event-v1:1', [], [], {
        'undo_ack': {XML: replay_bean_ack}, 'undo_check': native, 'undo_expected': 'event-v1:0',
        'undo_ledger_bean': bean}


SHAPES = [
    ('C - new item type, generated model and Spring bean', shape_new_item_model_and_bean),
    ('S - new platform event listener and Spring bean', shape_new_event_listener_and_bean),
    ('Z - ImpEx row and its Spring query bean', shape_impex_with_query_bean),
    ('AA - Backoffice configuration and its Java service', shape_backoffice_java_config),
    ('B - item attribute, localized name and Backoffice column', shape_attribute_locales_backoffice),
    ('M - enum value and its localized name', shape_enum_value_and_locales),
    ('N - new prepare interceptor and its Spring mapping', shape_new_prepare_mapping),
    ('new setter and its XML value', shape_setter_value),
    ('new setter and its XML reference', shape_setter_ref),
    ('new populator class added to a converter', shape_new_populator_in_converter),
    ('class swap to a new subclass', shape_class_swap_to_new_subclass),
    ('property removal on a facade a web controller holds', shape_property_removal_on_a_web_held_facade),
    ('populator removed from a converter', shape_populator_removed_from_a_converter),
    ('new constructor argument', shape_new_constructor_argument),
    ('new resource field in a web controller and its bean', shape_new_resource_field_and_its_bean),
    ('new scanned populator added to a converter', shape_new_scanned_populator_in_a_converter),
    ('template value its child takes, after a save that added them', shape_template_value_its_child_takes),
    ('new OCC endpoint and its field set', shape_new_occ_endpoint_and_its_field_set),
    ('new ImpEx translator and the row that uses it', shape_new_impex_translator_and_its_row),
    ('new DTO property, the populator that fills it and the converter that runs it', shape_dto_field_populator_and_converter),
    ('new populator added to a converter by a modifyPopulatorList directive', shape_directive_adds_a_new_populator),
    ('new subclass that takes a service name over with an alias', shape_new_subclass_takes_a_name_over_with_an_alias),
    ('class deleted together with its bean', shape_class_deleted_with_its_bean),
    ('DTO property removed and its populator changed', shape_dto_property_removed_with_its_populator_line),
    ('new configuration key and the @Value field that reads it', shape_new_value_field_and_its_key),
    ('new job class, its bean and the ImpEx that registers it', shape_new_job_its_bean_and_its_impex),
    # Last: its undo leaves the restart note a removed DTO class needs.
    ('new DTO class, its populator and a new converter', shape_new_dto_class_populator_and_converter),
]

# ─── Runner ───────────────────────────────────────────────────────────────────

def restart_lines(lines):
    return [l for l in lines if 'Restart required' in l or 'WARN] Note:' in l or 'require restart' in l]

def run_shape(name, build, order):
    originals = {}
    ORDER['current'] = order
    built = build()
    files, check, expected, known = built[:4]
    # A save made before the one replayed, applied in its own order and required to stay live.
    setup = built[4] if len(built) > 4 else []
    opts = built[5] if len(built) > 5 else {}
    codegen = opts.get('codegen', False)
    for path, _, _ in setup + files:
        if path not in originals: originals[path] = path.read_text() if path.exists() else None
    sequence = files if order == 'forward' else list(reversed(files))
    ledger_clear()
    try:
        if setup:
            mark = len(agent_lines())
            for path, text, ack in setup:
                step = len(agent_lines())
                write(path, text)
                wait(lambda: any(ack(l) for l in since(step)), 90, 'the agent to handle ' + path.name)
            finish(mark, codegen)
            if ledger_open(): return ['the save before it left restart notes: ' + ' | '.join(ledger_open())]
        start = len(agent_lines())
        for path, text, ack in sequence:
            mark = len(agent_lines())
            write(path, text)
            # Deleting a source logs nothing; give the watcher time to see it before the next file.
            if text is None:
                time.sleep(3)
                continue
            wait(lambda: any(ack(l) for l in since(mark)), 90, 'the agent to handle ' + path.name)
            if 'undo_check' in opts:
                finish_ordered_step(mark, path)
        if 'undo_check' not in opts:
            finish(start, codegen)
        lines = since(start)
        actual = check() if callable(check) else hac(check)
        notes = [n for n in ledger_open() if not any(k in n for k in known)]
        problems = []
        if 'receipt' in opts and not any(opts['receipt'](line) for line in lines):
            problems.append('missing successful Backoffice configuration reset for ' + BO_CONFIG.name)
        if 'undo_check' in opts:
            print(f'   native [{order}] expected {expected!r}, observed {actual!r}')
        if actual != expected: problems.append(f'expected {expected!r}, the server has {actual!r}')
        if notes: problems.append('open restart notes: ' + ' | '.join(notes))
        passing = [re.sub(r'\x1b\[[0-9;]*m', '', n).split('[Reclazz]')[-1].strip() for n in restart_lines(lines)]
        if passing and not notes: print('   note during the save, resolved by its end:', passing[0][:160])
        return problems
    except Exception as error:
        if 'undo_check' in opts:
            print(f'   save [{order}] failed before undo: {error}')
        raise
    finally:
        if 'undo_check' in opts:
            # Preserve all notes even when a native read or an acknowledgement fails.
            try:
                print(f'   save [{order}] restart notes:', ' | '.join(ledger_open()) or '(none)')
            except Exception as error:
                print('   could not read save notes before restoring files:', error)
        mark = len(agent_lines())
        # Undone in the reverse of the order saved, so each order also replays its undo.
        undo = [path for path, _, _ in reversed(sequence)]
        undo += [path for path in originals if path not in undo]
        undo_error = None
        for path in undo:
            ack = opts.get('undo_ack', {}).get(path)
            if ack: step = len(agent_lines())
            original = originals[path]
            if original is None:
                if path.exists(): path.unlink()
                # The compiled class stays behind otherwise, and the next run (or the other order)
                # would find the class that it is meant to add.
                for compiled in compiled_outputs(path):
                    compiled.unlink()
            else: path.write_text(original)
            if ack and undo_error is None:
                try:
                    wait(lambda: any(ack(line) for line in since(step)), 90, 'undo of ' + path.name)
                    if 'undo_check' in opts:
                        finish_ordered_step(step, path)
                    else:
                        finish(step, codegen)
                except AssertionError as failure:
                    # Restore all originals even when the processing order cannot be verified.
                    undo_error = failure
        try: finish(mark, codegen and 'undo_check' not in opts)
        except AssertionError: pass
        # Undoing the save must bring the server back, or the next shape would read what this one left.
        notes = ledger_open()
        if 'undo_check' in opts:
            print(f'   undo [{order}] restart notes:', ' | '.join(notes) or '(none)')
            if 'undo_ledger_bean' in opts:
                listener = opts['undo_ledger_bean']
                matches = [n for n in notes if f'bean {listener}:' in n]
                print(f'   undo [{order}] ledger for {listener}:', ' | '.join(matches) or '(none)')
            restore_check = opts['undo_check']
            restored = restore_check() if callable(restore_check) else hac(restore_check)
            if restored != opts.get('undo_expected', 'true'):
                raise Dirty('native state after undo: ' + repr(restored) + '; notes: ' + repr(notes))
            if 'undo_receipt' in opts and not any(opts['undo_receipt'](line) for line in since(mark)):
                raise Dirty('Backoffice did not confirm the restored configuration; notes: ' + repr(notes))
        if 'undo_exact' in opts:
            print(f'   undo [{order}] restart notes:', ' | '.join(notes) or '(none)')
            # The digest appends a parenthesized age and optional occurrence count to each reason.
            left = [n for n in notes if n.rsplit(' (', 1)[0] != opts['undo_exact']]
        else:
            left = [n for n in notes if not any(k in n for k in opts.get('undo_known', []))]
        if undo_error:
            raise Dirty(str(undo_error))
        if left:
            raise Dirty('undoing the save left restart notes: ' + ' | '.join(left[:3]))

def write(path, text):
    """Writes the file, or deletes it (and what was compiled from it) for None."""
    if text is not None:
        path.write_text(text)
        return
    if path.exists(): path.unlink()
    for compiled in compiled_outputs(path): compiled.unlink()

def compiled_outputs(source):
    """Class files compiled from a source this replay created (inner classes included)."""
    if source.suffix != '.java': return []
    rel = source.relative_to(EXT)
    roots = {'src': EXT / 'classes', 'web/src': EXT / 'web/webroot/WEB-INF/classes'}
    for prefix, out in roots.items():
        if str(rel).startswith(prefix + '/'):
            package = Path(str(rel)[len(prefix) + 1:]).parent
            return sorted((out / package).glob(source.stem + '.class')) + sorted((out / package).glob(source.stem + '$*.class'))
    return []

class Dirty(Exception):
    pass

def precondition():
    """An unchanged save must leave no restart note: earlier edits must not be pending."""
    mark = len(agent_lines())
    ledger_clear()
    XML.write_text(XML.read_text())
    os.utime(XML)
    settle(mark)
    notes = ledger_open()
    if notes:
        sys.exit('An unchanged save of reclazztest-spring.xml leaves restart notes; restart the server before replaying:\n  '
                 + '\n  '.join(notes[:4]))

def main():
    selected = [(name, build) for name, build in SHAPES if not args.only or args.only in name]
    schema_shapes = [name.split(' - ')[0] for name, build in selected if build in
                     (shape_attribute_locales_backoffice, shape_enum_value_and_locales, shape_new_item_model_and_bean)]
    if schema_shapes:
        enabled = hac("return Class.forName('com.onurkat.reclazz.agent.ReclazzAgent', true, "
                      "ClassLoader.systemClassLoader).getMethod('getConfig').invoke(null).isAutoUpdateRunningSystem()")
        if enabled != 'true':
            sys.exit(', '.join(schema_shapes) + ' needs autoUpdateRunningSystem=true')
    precondition()
    failures, passed = [], 0
    for name, build in selected:
        for order in ([args.order] if args.order else ('forward', 'reverse')):
            try:
                problems = run_shape(name, build, order)
            except Dirty as dirty:
                print('FAIL', f'{name} [{order}]', '-', dirty, '- stopping: restart the server before replaying again')
                sys.exit(1)
            except Exception as failure:
                problems = [f'{type(failure).__name__}: {failure}']
            label = f'{name} [{order}]'
            if problems:
                failures.append(label + ': ' + '; '.join(problems)); print('FAIL', label, '-', '; '.join(problems))
            else:
                passed += 1; print('PASS', label)
    print(f'{passed} passed, {len(failures)} failed')
    sys.exit(1 if failures else 0)

main()
