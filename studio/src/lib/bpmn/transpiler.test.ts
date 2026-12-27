import { describe, expect, it } from 'vitest';
import { BpmnImportError, importBPMN } from './transpiler';
import type { APLNode } from '../apl/types';

const NS = 'xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"'
  + ' xmlns:camunda="http://camunda.org/schema/1.0/bpmn" xmlns:abada="https://abada.io/schema/bpmn"'
  + ' xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"';
const flow = (id: string, from: string, to: string, body = '') =>
  `<sequenceFlow id="${id}" sourceRef="${from}" targetRef="${to}">${body}</sequenceFlow>`;
const when = (expression: string) => `<conditionExpression xsi:type="tFormalExpression">${expression}</conditionExpression>`;
const file = (content: string, root = '') => `<?xml version="1.0"?><definitions ${NS}>${root}<process id="p" name="P">
  <startEvent id="start"/><endEvent id="end"/>${content}</process></definitions>`;
/** start → <step id="s"> → end */
const single = (step: string, root = '') => file(step + flow('f1', 'start', 's') + flow('f2', 's', 'end'), root);
const USER = '<userTask id="s" name="Review" camunda:candidateGroups="ops"/>';

const node = (xml: string, id = 's') =>
  importBPMN(xml).apl.flow.nodes.find((candidate) => candidate.id === id) as APLNode & Record<string, any>;
const problems = (xml: string): string[] => {
  try {
    importBPMN(xml);
  } catch (error) {
    if (error instanceof BpmnImportError) return error.problems;
    throw error;
  }
  return [];
};

describe('reading a BPMN file', () => {
  const prefixed = (prefix: string) => `<${prefix}definitions xmlns${prefix ? `:${prefix.slice(0, -1)}` : ''}="http://www.omg.org/spec/BPMN/20100524/MODEL">
    <${prefix}process id="p"><${prefix}startEvent id="a"/><${prefix}endEvent id="b"/>
    <${prefix}sequenceFlow id="f" sourceRef="a" targetRef="b"/></${prefix}process></${prefix}definitions>`;

  it.each(['bpmn:', 'bpmn2:', 'semantic:', ''])('reads the namespace whatever its prefix (%s)', (prefix) => {
    const { apl } = importBPMN(prefixed(prefix));
    expect(apl.flow.entry).toBe('a');
    expect(apl.flow.nodes).toMatchObject([{ id: 'a', type: 'webhook', next: 'b' }, { id: 'b', type: 'end' }]);
  });

  it('refuses a file that is not XML or not BPMN', () => {
    expect(() => importBPMN('hello')).toThrow(BpmnImportError);
    expect(() => importBPMN('<definitions xmlns="urn:other"/>')).toThrow(/not a BPMN 2.0 file/);
    expect(() => importBPMN(`<definitions ${NS}/>`)).toThrow(/no process/);
  });

  it('gives ids APL accepts to steps whose BPMN id is not one, and says so', () => {
    const { apl, notes } = importBPMN(single(USER).replaceAll('"s"', '"_6-1.a"'));
    expect(apl.flow.nodes.map((candidate) => candidate.id)).toContain('n_6-1_a');
    expect(apl.flow.nodes.find((candidate) => candidate.id === 'start')?.next).toBe('n_6-1_a');
    expect(notes.join()).toContain('_6-1.a');
  });

  it('keeps names and documentation', () => {
    expect(node(single('<userTask id="s" name="Check&#10;it" camunda:candidateGroups="ops"><documentation>Why</documentation></userTask>')))
      .toMatchObject({ name: 'Check it', description: 'Why' });
  });
});

describe('steps', () => {
  it('imports an external task, with or without camunda:type="external"', () => {
    expect(node(single('<serviceTask id="s" name="Send email with AI" camunda:type="external" camunda:topic="mail"/>')))
      .toMatchObject({ type: 'engine-task', service: 'mail', next: 'end' });
  });

  it('imports only the abada:agent topic as an agent', () => {
    expect(node(single('<serviceTask id="s" camunda:topic="abada:agent"/>'))).toMatchObject({ type: 'agent' });
  });

  it('refuses a Java delegate instead of replacing it with a script', () => {
    expect(problems(single('<serviceTask id="s" name="Pay" camunda:class="com.acme.Pay"/>')))
      .toEqual([expect.stringMatching(/serviceTask "Pay" \(s\).*camunda:class/)]);
  });

  it('leaves a missing topic or assignment empty, with a note', () => {
    const service = importBPMN(single('<serviceTask id="s"/>'));
    expect(service.apl.flow.nodes.find((n) => n.id === 's')).toMatchObject({ type: 'engine-task', service: '' });
    expect(service.notes).toEqual([expect.stringContaining('no topic')]);
    const user = importBPMN(single('<userTask id="s"/>'));
    expect(user.apl.flow.nodes.find((n) => n.id === 's')).toMatchObject({ type: 'human-input', assignees: [] });
    expect(user.notes).toEqual([expect.stringContaining('nobody assigned')]);
  });

  it('imports groups as is and says when a named person becomes a group', () => {
    expect(importBPMN(single(USER))).toMatchObject({ notes: [] });
    expect(node(single(USER))).toMatchObject({ assignees: ['ops'] });
    const person = importBPMN(single('<userTask id="s" camunda:assignee="alice" camunda:candidateGroups="ops"/>'));
    expect(person.apl.flow.nodes.find((n) => n.id === 's')).toMatchObject({ assignees: ['ops', 'alice'] });
    expect(person.notes).toEqual([expect.stringContaining('alice')]);
  });

  it('reads Abada and standard BPMN assignments', () => {
    expect(node(single(`<userTask id="s"><extensionElements><abada:assignment candidateGroups="a,b"/></extensionElements></userTask>`)))
      .toMatchObject({ assignees: ['a', 'b'] });
    expect(node(single(`<userTask id="s"><potentialOwner><resourceAssignmentExpression><formalExpression>group:c</formalExpression>
      </resourceAssignmentExpression></potentialOwner></userTask>`))).toMatchObject({ assignees: ['c'] });
  });

  it('keeps the Abada service level, outcomes and loop bound', () => {
    expect(node(single(`<userTask id="s" camunda:candidateGroups="ops" abada:slaHours="4" abada:escalateTo="leads"
      abada:outcomes="approve,reject" abada:commentRequired="reject" abada:maxIterations="3" abada:onExhausted="end"/>`)))
      .toMatchObject({
        sla_hours: 4, escalate_to: ['leads'], loop: { max_iterations: 3, on_exhausted: 'end' },
        outcomes: { approve: { next: 'end' }, reject: { next: 'end', comment: 'required' } },
      });
  });

  it('refuses a script that is not JavaScript or has no body', () => {
    expect(node(single('<scriptTask id="s" scriptFormat="javascript"><script>1</script></scriptTask>')))
      .toMatchObject({ type: 'script', script: '1' });
    expect(problems(single('<scriptTask id="s" scriptFormat="groovy"><script>x</script></scriptTask>'))).toHaveLength(1);
    expect(problems(single('<scriptTask id="s" scriptFormat="javascript"/>'))).toHaveLength(1);
  });

  it.each(['task', 'sendTask', 'receiveTask', 'manualTask', 'callActivity', 'subProcess', 'transaction',
    'adHocSubProcess', 'intermediateThrowEvent', 'complexGateway', 'businessRuleTask'])('refuses %s by name', (type) => {
    expect(problems(single(`<${type} id="s" name="Step"/>`))).toEqual([expect.stringContaining(`${type} "Step" (s)`)]);
  });

  it('refuses markers, listeners, input/output mappings and directives of other engines', () => {
    const task = (attributes: string, children = '') =>
      single(`<userTask id="s" camunda:candidateGroups="ops" ${attributes}>${children}</userTask>`);
    expect(problems(task('', '<standardLoopCharacteristics/>'))).toHaveLength(1);
    expect(problems(task('', '<multiInstanceLoopCharacteristics/>'))).toHaveLength(1);
    expect(problems(task('isForCompensation="true"'))).toHaveLength(1);
    expect(problems(task('', '<extensionElements><camunda:taskListener/></extensionElements>'))).toHaveLength(1);
    expect(problems(task('camunda:asyncBefore="true"'))).toHaveLength(1);
    expect(problems(task('xmlns:flowable="http://flowable.org/bpmn" flowable:assignee="a"'))).toHaveLength(1);
    expect(problems(task('', '<extensionElements><z:userTask xmlns:z="http://camunda.org/schema/zeebe/1.0"/></extensionElements>')))
      .toHaveLength(1);
  });

  it('notes descriptive content that has no place in APL', () => {
    const { notes } = importBPMN(single(`${USER}<laneSet id="l"><lane id="l1"/><lane id="l2"/></laneSet><textAnnotation id="t"/>`));
    expect(notes).toEqual([expect.stringMatching(/2 lanes.*1 text annotation/)]);
    expect(importBPMN(single('<userTask id="s" camunda:candidateGroups="ops" camunda:dueDate="x"/>')).notes)
      .toEqual([expect.stringContaining('camunda:dueDate')]);
  });
});

describe('structure', () => {
  it('refuses several start events, typed events and a missing start', () => {
    expect(problems(single(`${USER}<startEvent id="other"/>`))).toEqual([expect.stringContaining('other')]);
    expect(problems(single(USER).replace('<startEvent id="start"/>',
      '<startEvent id="start"><messageEventDefinition/></startEvent>'))).toEqual([expect.stringContaining('start')]);
    expect(problems(single(USER).replace('<endEvent id="end"/>',
      '<endEvent id="end"><terminateEventDefinition/></endEvent>'))).toEqual([expect.stringContaining('end')]);
    expect(problems(single(USER).replace('<startEvent id="start"/>', ''))).toEqual([expect.stringContaining('start event')]);
  });

  it('refuses a second process with steps and skips an empty pool', () => {
    const add = (process: string) => single(USER).replace('<process id="p"', `${process}<process id="p"`);
    expect(problems(add('<process id="q"><task id="t"/></process>'))).not.toHaveLength(0);
    expect(importBPMN(add('<process id="q"/>')).apl.metadata.name).toBe('P');
  });

  it('refuses a split or a condition that does not leave a gateway', () => {
    expect(problems(file(USER + flow('f1', 'start', 's') + flow('f2', 's', 'end') + flow('f3', 's', 'start'))))
      .toEqual([expect.stringContaining('2 outgoing')]);
    expect(problems(file(USER + flow('f1', 'start', 's') + flow('f2', 's', 'end', when('${a}')))))
      .toEqual([expect.stringContaining('condition')]);
  });

  it('notes a step that leads nowhere', () => {
    expect(importBPMN(file(USER + flow('f1', 'start', 's'))).notes).toEqual([expect.stringContaining('outgoing')]);
  });

  it('reports every problem at once', () => {
    expect(problems(single('<receiveTask id="s"/><manualTask id="m"/>'))).toHaveLength(2);
  });
});

describe('gateways', () => {
  const split = (type: string, attributes: string, first: string, second: string) =>
    file(`${USER}<${type} id="g" ${attributes}/>${flow('f0', 'start', 'g')}${flow('a', 'g', 's', first)}`
      + `${flow('b', 'g', 'end', second)}${flow('f2', 's', 'end')}`);

  it.each(['exclusiveGateway', 'inclusiveGateway'])('makes the default flow of an %s the else rule', (type) => {
    expect(node(split(type, 'default="a"', '', when('${x}')), 'g').rules)
      .toEqual([{ if: '${x}', then: 'end' }, { else: 's', then: 's' }]);
  });

  it('refuses a flow with neither a condition nor the default mark', () => {
    expect(problems(split('exclusiveGateway', '', '', when('${x}')))).toEqual([expect.stringContaining('(a)')]);
  });

  it('notes that the last rule becomes the default when none is marked', () => {
    const { notes } = importBPMN(split('exclusiveGateway', '', when('${y}'), when('${x}')));
    expect(notes).toEqual([expect.stringContaining('no default flow')]);
  });

  it('refuses a condition after a parallel gateway', () => {
    expect(problems(split('parallelGateway', '', '', when('${x}')))).toEqual([expect.stringContaining('condition')]);
    expect(node(split('parallelGateway', '', '', ''), 'g').branches).toEqual(['s', 'end']);
  });
});

describe('events', () => {
  const root = '<message id="m1" name="Paid"/><signal id="s1" name="Stop"/><error id="e1" errorCode="REFUSED"/>';
  const timer = (value = 'PT1H') => `<timerEventDefinition><timeDuration xsi:type="tFormalExpression">${value}</timeDuration></timerEventDefinition>`;
  const catching = (definition: string) => single(`<intermediateCatchEvent id="s">${definition}</intermediateCatchEvent>`, root);

  it('imports message, signal and duration timer catch events', () => {
    expect(node(catching('<messageEventDefinition messageRef="m1"/>'))).toMatchObject({ type: 'message-catch', message: 'Paid' });
    expect(node(catching('<signalEventDefinition signalRef="s1"/>'))).toMatchObject({ type: 'signal', signal: 'Stop' });
    expect(node(catching(timer()))).toMatchObject({ type: 'timer', duration: 'PT1H' });
  });

  it('refuses other catch events', () => {
    expect(problems(catching('<conditionalEventDefinition/>'))).toHaveLength(1);
    expect(problems(catching('<timerEventDefinition><timeCycle>R/PT1H</timeCycle></timerEventDefinition>')))
      .toEqual([expect.stringContaining('only start a process')]);
    expect(problems(catching('<timerEventDefinition/>'))).toHaveLength(1);
    expect(problems(catching('<messageEventDefinition/>'))).toHaveLength(1);
    expect(problems(catching(`<messageEventDefinition messageRef="m1"/>${timer()}`))).toHaveLength(1);
  });

  const boundary = (events: string, task = USER) => file(`${task}<userTask id="late" camunda:candidateGroups="ops"/>${events}`
    + flow('f1', 'start', 's') + flow('f2', 's', 'end') + flow('f3', 'late', 'end'), root);

  it('keeps timer and error boundary events', () => {
    const xml = boundary(`<boundaryEvent id="b1" attachedToRef="s">${timer('P2D')}</boundaryEvent>${flow('t', 'b1', 'late')}`
      + `<boundaryEvent id="b2" attachedToRef="s"><errorEventDefinition/></boundaryEvent>${flow('e', 'b2', 'end')}`
      + `<boundaryEvent id="b3" attachedToRef="s"><errorEventDefinition errorRef="e1"/></boundaryEvent>${flow('e2', 'b3', 'late')}`);
    expect(node(xml)).toMatchObject({
      next: 'end', on_timeout: { after: 'P2D', then: 'late' },
      on_error: [{ code: 'REFUSED', then: 'late' }, { then: 'end' }],
    });
  });

  it('refuses the boundary events APL cannot express', () => {
    const one = (attributes: string, definition: string, task?: string) => problems(boundary(
      `<boundaryEvent id="b" attachedToRef="s" ${attributes}>${definition}</boundaryEvent>${flow('t', 'b', 'late')}`, task));
    expect(one('cancelActivity="false"', timer())).toHaveLength(1);
    expect(one('', '<messageEventDefinition messageRef="m1"/>')).toHaveLength(1);
    expect(one('', timer(), '<scriptTask id="s" scriptFormat="javascript"><script>1</script></scriptTask>')).toHaveLength(1);
  });

  it('imports an event gateway and refuses one whose branches are not catch events', () => {
    const gateway = (second: string) => file(`<eventBasedGateway id="g"/>
      <intermediateCatchEvent id="c1"><messageEventDefinition messageRef="m1"/></intermediateCatchEvent>${second}`
      + flow('f0', 'start', 'g') + flow('f1', 'g', 'c1') + flow('f2', 'g', 'c2') + flow('f3', 'c1', 'end') + flow('f4', 'c2', 'end'), root);
    const imported = importBPMN(gateway(`<intermediateCatchEvent id="c2">${timer()}</intermediateCatchEvent>`)).apl.flow.nodes;
    expect(imported.map((n) => n.id).sort()).toEqual(['end', 'g', 'start']);
    expect(imported.find((n) => n.id === 'g')).toMatchObject({ events: [
      { type: 'message-catch', message: 'Paid', next: 'end' }, { type: 'timer', duration: 'PT1H', next: 'end' }] });
    expect(problems(gateway('<userTask id="c2" camunda:candidateGroups="ops"/>'))).toHaveLength(1);
  });
});

describe('messages and schedules', () => {
  const MESSAGE = '<message id="m1" name="order.placed"/>';
  const starting = (definitions: string) => single(USER, MESSAGE)
    .replace('<startEvent id="start"/>', `<startEvent id="start">${definitions}</startEvent>`);
  const timed = (body: string, zone = '') => `<timerEventDefinition ${zone}>${body}</timerEventDefinition>`;
  const PARIS = 'abada:timezone="Europe/Paris"';

  it('imports message and timer starts as triggers', () => {
    expect(node(starting('<messageEventDefinition messageRef="m1"/>'
      + timed('<timeCycle>0 0 8 ? * MON-FRI</timeCycle>', PARIS)
      + timed('<timeCycle>R3/2027-01-04T06:00:00Z/PT2H</timeCycle>') + timed('<timeCycle>R/P1D</timeCycle>')
      + timed('<timeDate>2027-01-25T09:00:00Z</timeDate>')), 'start').triggers).toEqual([
      { message: 'order.placed' },
      { cron: '0 8 ? * MON-FRI', timezone: 'Europe/Paris' },
      { every: 'PT2H', from: '2027-01-04T06:00:00Z', times: 3 },
      { every: 'P1D' },
      { at: '2027-01-25T09:00:00Z' },
    ]);
    expect(node(single(USER), 'start')).not.toHaveProperty('triggers');
  });

  it.each([
    ['<signalEventDefinition/>', 'message or a timer'],
    ['<messageEventDefinition/>', 'message with a name'],
    ['<eventDefinitionRef>x</eventDefinitionRef>', 'as a reference'],
    [timed('<timeDuration>PT1H</timeDuration>'), 'not a duration'],
    [timed('<timeDate>${when}</timeDate>'), 'written out'],
    [timed('<timeCycle>30 0 8 * * ?</timeCycle>'), '0 seconds'],
    [timed('<timeCycle>0 0 8 ? * 2-6</timeCycle>'), 'write MON'],
    [timed('<timeCycle>${cycle}</timeCycle>'), 'not a cron'],
    [timed('<timeCycle>R/PT1H/2027-01-01</timeCycle>'), 'R/interval'],
  ])('refuses the start %s', (definitions, reason) => {
    expect(problems(starting(definitions))).toEqual([expect.stringMatching(new RegExp(`\\(start\\): .*${reason}`))]);
  });

  it('imports waits for a date or the next occurrence of a schedule', () => {
    const waiting = (body: string) => single(`<intermediateCatchEvent id="s">${timed(body, PARIS)}</intermediateCatchEvent>`);
    expect(node(waiting('<timeDate>${due_date}</timeDate>')))
      .toMatchObject({ type: 'timer', at: '${due_date}', timezone: 'Europe/Paris' });
    expect(node(waiting('<timeCycle>0 9 * * 1-5</timeCycle>'))).toMatchObject({ type: 'timer', cron: '0 9 * * 1-5' });
  });

  it('imports a send task and a throwing event, and asks which variables to send', () => {
    const task = single('<sendTask id="s" messageRef="m1" abada:correlationKey="${order_id}" abada:messageVariables="a, b"/>', MESSAGE);
    expect(node(task)).toMatchObject({ type: 'message-send', message: 'order.placed', correlation_key: '${order_id}',
      variables: { a: '${a}', b: '${b}' }, next: 'end' });
    expect(importBPMN(task).notes).toEqual([]);
    const thrown = (attributes = '') =>
      single(`<intermediateThrowEvent id="s" ${attributes}><messageEventDefinition messageRef="m1"/></intermediateThrowEvent>`, MESSAGE);
    expect(node(thrown())).toMatchObject({ type: 'message-send', correlation_key: '${correlationKey}' });
    expect(node(thrown('abada:correlationKey="none"'))).not.toHaveProperty('correlation_key');
    expect(importBPMN(thrown()).notes.join()).toContain('sends no variables');
  });

  it('imports a message end event as a send step and an end', () => {
    const xml = single(USER, MESSAGE).replace('<endEvent id="end"/>',
      '<endEvent id="end" name="Tell them"><messageEventDefinition messageRef="m1"/></endEvent>');
    expect(node(xml, 'end')).toMatchObject({ type: 'message-send', name: 'Tell them', next: 'end_end' });
    expect(node(xml, 'end_end')).toEqual({ id: 'end_end', type: 'end' });
  });

  it('refuses a send step that runs code or a worker instead', () => {
    expect(problems(single('<sendTask id="s" messageRef="m1" camunda:topic="mail"/>', MESSAGE)))
      .toEqual([expect.stringContaining('camunda:topic')]);
  });
});
