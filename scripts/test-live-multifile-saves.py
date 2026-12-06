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

parser = argparse.ArgumentParser()
parser.add_argument('--hybris', type=Path, default=Path(os.environ.get('RECLAZZ_SAP_HOME', Path.home() / 'Projects/reclazz-sap/hybris')))
parser.add_argument('--base', default='https://localhost:9102')
parser.add_argument('--only', help='run shapes whose name contains this text')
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
def hac(script):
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
    request = urllib.request.Request(args.base + '/console/scripting/execute', data=urllib.parse.urlencode({'script': script, 'scriptType': 'groovy', 'commit': 'false'}).encode(),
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

SHAPES = [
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
]

# ─── Runner ───────────────────────────────────────────────────────────────────

def restart_lines(lines):
    return [l for l in lines if 'Restart required' in l or 'WARN] Note:' in l or 'require restart' in l]

def run_shape(name, build, order):
    originals = {}
    built = build()
    files, check, expected, known = built[:4]
    # A save made before the one replayed, applied in its own order and required to stay live.
    setup = built[4] if len(built) > 4 else []
    for path, _, _ in setup + files:
        if path not in originals: originals[path] = path.read_text() if path.exists() else None
    sequence = files if order == 'forward' else list(reversed(files))
    ledger_clear()
    try:
        if setup:
            mark = len(agent_lines())
            for path, text, ack in setup:
                step = len(agent_lines())
                path.write_text(text)
                wait(lambda: any(ack(l) for l in since(step)), 90, 'the agent to handle ' + path.name)
            settle(mark)
            if ledger_open(): return ['the save before it left restart notes: ' + ' | '.join(ledger_open())]
        start = len(agent_lines())
        for path, text, ack in sequence:
            mark = len(agent_lines())
            path.write_text(text)
            wait(lambda: any(ack(l) for l in since(mark)), 90, 'the agent to handle ' + path.name)
        settle(start)
        lines = since(start)
        actual = check() if callable(check) else hac(check)
        notes = [n for n in ledger_open() if not any(k in n for k in known)]
        problems = []
        if actual != expected: problems.append(f'expected {expected!r}, the server has {actual!r}')
        if notes: problems.append('open restart notes: ' + ' | '.join(notes))
        passing = [re.sub(r'\x1b\[[0-9;]*m', '', n).split('[Reclazz]')[-1].strip() for n in restart_lines(lines)]
        if passing and not notes: print('   note during the save, resolved by its end:', passing[0][:160])
        return problems
    finally:
        mark = len(agent_lines())
        # Undone in the reverse of the order saved, so each order also replays its undo.
        undo = [path for path, _, _ in reversed(sequence)]
        undo += [path for path in originals if path not in undo]
        for path in undo:
            original = originals[path]
            if original is None:
                if path.exists(): path.unlink()
            else: path.write_text(original)
        try: settle(mark)
        except AssertionError: pass
        # Undoing the save must bring the server back, or the next shape would read what this one left.
        left = ledger_open()
        if left:
            raise Dirty('undoing the save left restart notes: ' + ' | '.join(left[:3]))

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
    hac('return 1')  # fail early when HAC is not reachable
    precondition()
    failures, passed = [], 0
    for name, build in SHAPES:
        if args.only and args.only not in name: continue
        for order in ('forward', 'reverse'):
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
