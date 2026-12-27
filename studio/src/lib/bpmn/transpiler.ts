import {
  APLDecisionTableRule,
  APLDocument,
  APLEventGatewayChild,
  APLHitPolicy,
  APLNode,
  APLOnError,
  APLStartTrigger,
  APLValue,
  Loop,
  OnTimeout,
  Outcomes,
} from '../apl/types';
import { normalizeTableInputs } from '../apl/parser';
import { getDefaultAgentModel } from '@/lib/agentModels';
import { attribute, parseXml, XmlElement } from './xml';

const BPMN = 'http://www.omg.org/spec/BPMN/20100524/MODEL';
const CAMUNDA = 'http://camunda.org/schema/1.0/bpmn';
const ABADA = 'https://abada.io/schema/bpmn';
/** Engines whose directives Abada does not read. */
const OTHER_ENGINES: Record<string, string> = {
  'http://flowable.org/bpmn': 'Flowable',
  'http://activiti.org/bpmn': 'Activiti',
  'http://camunda.org/schema/zeebe/1.0': 'Camunda 8',
};

/** Steps the importer reads, to import them or to refuse them by name. */
const STEPS = new Set(['startEvent', 'endEvent', 'intermediateCatchEvent', 'intermediateThrowEvent', 'sendTask', 'userTask', 'serviceTask', 'scriptTask',
  'businessRuleTask', 'exclusiveGateway', 'inclusiveGateway', 'parallelGateway', 'eventBasedGateway']);
const GATEWAYS = new Set(['exclusiveGateway', 'inclusiveGateway', 'parallelGateway', 'eventBasedGateway']);
/** Process content that is not a step and changes nothing at runtime. */
const STRUCTURE = new Set(['documentation', 'extensionElements', 'ioSpecification', 'property', 'auditing',
  'monitoring', 'supports', 'association', 'dataObject', 'sequenceFlow', 'boundaryEvent', 'laneSet']);
/** Descriptive content the author should know is not in the APL document. */
const DESCRIPTIVE: Record<string, string> = {
  dataObjectReference: 'data object',
  dataStoreReference: 'data store',
  textAnnotation: 'text annotation',
  group: 'group',
};

/** Camunda attributes the importer maps. */
const CAMUNDA_MAPPED = new Set(['assignee', 'candidateUsers', 'candidateGroups', 'formKey', 'topic', 'class']);
/** Camunda attributes and extension elements that change what a step does (same lists as the engine). */
const CAMUNDA_EXECUTION = new Set(['delegateExpression', 'expression', 'type', 'resultVariable', 'asyncBefore',
  'asyncAfter', 'exclusive', 'calledElementBinding', 'calledElementVersion', 'inputOutput', 'executionListener',
  'taskListener', 'connector', 'field', 'formData', 'in', 'out', 'errorEventDefinition', 'resource']);

/** The file was refused: `problems` names every element that cannot be imported. */
export class BpmnImportError extends Error {
  constructor(readonly summary: string, readonly problems: string[] = []) {
    super([summary, ...problems].join('\n'));
    this.name = 'BpmnImportError';
  }
}

export interface BpmnImport {
  apl: APLDocument;
  /** What the author should check: adjusted, incomplete or left-out content. */
  notes: string[];
}

/** Coerces a string back to the typed value the engine stored. */
const coerceValue = (raw: string): APLValue => {
  if (raw === 'true') return true;
  if (raw === 'false') return false;
  if (/^-?\d+(\.\d+)?$/.test(raw)) return Number(raw);
  return raw;
};

const listOf = (value: string | undefined): string[] =>
  (value ?? '').split(',').map((entry) => entry.trim()).filter(Boolean);

const plural = (count: number, noun: string): string => `${count} ${noun}${count === 1 ? '' : 's'}`;

const childrenOf = (element: XmlElement | undefined, name: string, namespace = BPMN): XmlElement[] =>
  (element?.children ?? []).filter((child) => child.name === name && child.namespace === namespace);
const childOf = (element: XmlElement | undefined, name: string, namespace = BPMN): XmlElement | undefined =>
  childrenOf(element, name, namespace)[0];
const idOf = (element: XmlElement): string => attribute(element, 'id') ?? '';
const nameOf = (element: XmlElement): string | undefined =>
  attribute(element, 'name')?.replace(/\s+/g, ' ').slice(0, 255);
const label = (element: XmlElement): string => {
  const name = nameOf(element);
  return `${element.name}${name ? ` "${name}"` : ''} (${idOf(element) || 'no id'})`;
};
const eventDefinitions = (event: XmlElement): XmlElement[] =>
  event.children.filter((child) => child.namespace === BPMN && /eventDefinition(Ref)?$/i.test(child.name));

/** Gives every step an id that APL accepts, unchanged when it already is one. */
function aplIds(elements: XmlElement[]): Map<string, string> {
  const ids = elements.map(idOf);
  const taken = new Set(ids);
  const mapped = new Map<string, string>();
  ids.forEach((id) => {
    if (/^[a-zA-Z][a-zA-Z0-9_-]*$/.test(id)) {
      mapped.set(id, id);
      return;
    }
    const clean = id.replace(/[^a-zA-Z0-9_-]/g, '_');
    const base = /^[a-zA-Z]/.test(clean) ? clean : `n${clean}`;
    let candidate = base;
    for (let suffix = 2; taken.has(candidate); suffix++) candidate = `${base}_${suffix}`;
    taken.add(candidate);
    mapped.set(id, candidate);
  });
  return mapped;
}

/** When a timer fires, in the words of APL. */
type Schedule = Pick<APLStartTrigger, 'at' | 'cron' | 'every' | 'from' | 'times' | 'timezone'> & { duration?: string };

/** Converts one BPMN process; collects every problem instead of stopping at the first. */
class ProcessImporter {
  readonly problems: string[] = [];
  readonly notes: string[] = [];
  private readonly flows: XmlElement[];
  private readonly steps: XmlElement[];
  private readonly boundaries: XmlElement[];
  private readonly ids: Map<string, string>;

  constructor(private readonly root: XmlElement, private readonly process: XmlElement) {
    this.flows = childrenOf(process, 'sequenceFlow');
    this.boundaries = childrenOf(process, 'boundaryEvent');
    this.steps = process.children.filter((child) => child.namespace === BPMN && STEPS.has(child.name));
    this.ids = aplIds(this.steps);
  }

  run(): APLDocument {
    this.checkContent();
    this.checkFlows();
    // Catch events after an event-based gateway become its inline `events`.
    const competing = new Set(this.steps.filter((step) => step.name === 'eventBasedGateway')
      .flatMap((gateway) => this.outgoing(gateway).map((flow) => attribute(flow, 'targetRef'))));
    const nodes = this.steps
      .filter((step) => !(step.name === 'intermediateCatchEvent' && competing.has(idOf(step))))
      .flatMap((step) => this.node(step) ?? []);
    this.steps.filter((step) => step.name !== 'endEvent' && !this.outgoing(step).length)
      .forEach((step) => this.notes.push(`${label(step)} has no outgoing flow: connect it to an end event.`));
    const renamed = [...this.ids].filter(([from, to]) => from !== to);
    if (renamed.length) {
      this.notes.push(`${plural(renamed.length, 'step id')} adjusted to the characters APL allows: `
        + `${renamed.map(([from, to]) => `${from} → ${to}`).join(', ')}.`);
    }
    const documentation = childOf(this.process, 'documentation')?.text;
    const start = this.steps.find((step) => step.name === 'startEvent');
    return {
      version: 'abada.io/v1',
      metadata: {
        name: nameOf(this.process) || idOf(this.process) || 'Imported Process',
        ...(documentation ? { description: documentation } : {}),
        owner: 'imported-user',
      },
      flow: { entry: start ? this.id(idOf(start)) : '', nodes },
    };
  }

  private refuse(element: XmlElement, reason: string): undefined {
    this.problems.push(`${label(element)}: ${reason}`);
    return undefined;
  }

  private id(bpmnId: string): string {
    return this.ids.get(bpmnId) ?? bpmnId;
  }

  private outgoing(step: XmlElement): XmlElement[] {
    return this.flows.filter((flow) => attribute(flow, 'sourceRef') === idOf(step));
  }

  private target(flow: XmlElement): string {
    return this.id(attribute(flow, 'targetRef') ?? '');
  }

  private next(step: XmlElement): string | undefined {
    const flow = this.outgoing(step)[0];
    return flow && this.target(flow);
  }

  private checkContent(): void {
    const starts = this.steps.filter((step) => step.name === 'startEvent');
    if (!starts.length) this.problems.push(`${label(this.process)}: has no start event`);
    starts.slice(1).forEach((start) => this.refuse(start, 'a process has exactly one start event'));

    const leftOut = new Map<string, number>();
    const leaveOut = (noun: string) => leftOut.set(noun, (leftOut.get(noun) ?? 0) + 1);
    const countLanes = (laneSet: XmlElement): void => childrenOf(laneSet, 'lane').forEach((lane) => {
      leaveOut('lane');
      childrenOf(lane, 'childLaneSet').forEach(countLanes);
    });
    this.process.children.filter((child) => child.namespace === BPMN).forEach((child) => {
      if (child.name === 'laneSet') countLanes(child);
      else if (DESCRIPTIVE[child.name]) leaveOut(DESCRIPTIVE[child.name]);
      else if (!STEPS.has(child.name) && !STRUCTURE.has(child.name)) this.refuse(child, 'this element is not supported');
    });
    if (leftOut.size) {
      this.notes.push(`Not imported, because APL has no place for it: ${
        [...leftOut].map(([noun, count]) => plural(count, noun)).join(', ')}.`);
    }

    this.checkDirectives(this.process);
    [...this.steps, ...this.boundaries].forEach((step) => {
      this.checkDirectives(step);
      if (step.children.some((child) => child.namespace === BPMN && child.name.endsWith('LoopCharacteristics'))) {
        this.refuse(step, 'loop and multi-instance markers are not supported');
      }
      if (['true', '1'].includes(attribute(step, 'isForCompensation') ?? '')) {
        this.refuse(step, 'compensation is not supported');
      }
    });
  }

  /** Vendor directives are mapped, refused when they change execution, or noted. */
  private checkDirectives(element: XmlElement): void {
    const extensions = childOf(element, 'extensionElements')?.children ?? [];
    [...element.attributes, ...extensions].forEach((directive) => {
      const { namespace, name } = directive;
      if (OTHER_ENGINES[namespace]) {
        this.refuse(element, `uses the ${OTHER_ENGINES[namespace]} extension "${name}"`);
      }
      if (namespace !== CAMUNDA) return;
      const topic = attribute(element, 'topic', CAMUNDA);
      if ('value' in directive && (CAMUNDA_MAPPED.has(name)
        || (name === 'type' && directive.value === 'external' && topic))) return;
      if (name === 'properties' && (topic === 'abada:agent' || topic === 'abada:dmn')) return;
      if (CAMUNDA_EXECUTION.has(name)) this.refuse(element, `camunda:${name} is not supported`);
      else this.notes.push(`${label(element)}: camunda:${name} is not imported.`);
    });
  }

  /** Only gateways split a path, and only exclusive and inclusive ones read conditions. */
  private checkFlows(): void {
    this.steps.forEach((step) => {
      const outgoing = this.outgoing(step);
      if (!GATEWAYS.has(step.name) && outgoing.length > 1) {
        this.refuse(step, `has ${outgoing.length} outgoing flows; add a gateway after it`);
      }
      if (step.name === 'exclusiveGateway' || step.name === 'inclusiveGateway') return;
      outgoing.filter((flow) => childOf(flow, 'conditionExpression')).forEach((flow) =>
        this.refuse(flow, 'a condition is only read on a flow that leaves an exclusive or inclusive gateway'));
    });
  }

  private node(step: XmlElement): APLNode | APLNode[] | undefined {
    const name = nameOf(step);
    const base = {
      id: this.id(idOf(step)),
      ...(name ? { name } : {}),
      description: childOf(step, 'documentation')?.text || name,
      ...this.loop(step),
    };
    const next = this.next(step);
    switch (step.name) {
      case 'startEvent': {
        const triggers = this.triggers(step);
        return triggers && ({ ...base, type: 'webhook', ...(triggers.length ? { triggers } : {}), next } as APLNode);
      }
      case 'endEvent': {
        if (!eventDefinitions(step).length) return { ...base, type: 'end' } as APLNode;
        // APL sends the message in a step of its own, then ends.
        const end = this.freeId(`${base.id}_end`);
        const sent = this.messageSend(step, base, end);
        return sent && [sent, { id: end, type: 'end' } as APLNode];
      }
      case 'intermediateThrowEvent':
      case 'sendTask':
        return this.messageSend(step, base, next);
      case 'intermediateCatchEvent': {
        const caught = this.caught(step);
        return caught && ({ ...base, ...caught, next } as APLNode);
      }
      case 'userTask':
        return this.userTask(step, base, next);
      case 'serviceTask':
        return this.serviceTask(step, base, next);
      case 'scriptTask': {
        const script = childOf(step, 'script')?.text;
        if (!/^(javascript|ecmascript)$/i.test(attribute(step, 'scriptFormat') ?? '')) {
          return this.refuse(step, 'only JavaScript scripts are supported');
        }
        if (!script) return this.refuse(step, 'the script is empty');
        return { ...base, type: 'script', script, format: 'javascript', next } as APLNode;
      }
      case 'businessRuleTask':
        return this.decisionTable(step, base, next);
      case 'eventBasedGateway':
        return this.eventGateway(step, base);
      case 'parallelGateway': {
        // One branch per outgoing flow; with a single successor it is a join.
        const targets = this.outgoing(step).map((flow) => this.target(flow));
        return { ...base, type: 'parallel', ...(targets.length >= 2 ? { branches: targets } : { next }) } as APLNode;
      }
      case 'inclusiveGateway':
        return { ...base, type: 'inclusive',
          ...(this.outgoing(step).length >= 2 ? { rules: this.rules(step) } : { next }) } as APLNode;
      default:
        return { ...base, type: 'condition', rules: this.rules(step) } as APLNode;
    }
  }

  /** `abada:maxIterations` and `abada:onExhausted`: the bound of a cycle back to this step. */
  private loop(step: XmlElement): { loop?: Loop } {
    const max = attribute(step, 'maxIterations', ABADA);
    const exhausted = attribute(step, 'onExhausted', ABADA);
    return max ? { loop: { max_iterations: Number(max), ...(exhausted ? { on_exhausted: this.id(exhausted) } : {}) } } : {};
  }

  /** An APL id no step uses yet. */
  private freeId(wanted: string): string {
    const taken = new Set(this.ids.values());
    let id = wanted;
    for (let suffix = 2; taken.has(id); suffix++) id = `${wanted}_${suffix}`;
    this.ids.set(id, id);
    return id;
  }

  /** The messages and schedules that start an instance; undefined once refused. */
  private triggers(start: XmlElement): APLStartTrigger[] | undefined {
    const triggers = this.unlessShared(start)?.map((definition): APLStartTrigger | undefined => {
      if (definition.name === 'messageEventDefinition') {
        const message = this.referenced('message', attribute(definition, 'messageRef'));
        return message ? { message } : this.refuse(start, 'needs a message with a name');
      }
      if (definition.name !== 'timerEventDefinition') {
        return this.refuse(start, 'only a message or a timer can start a process');
      }
      const timer = this.timer(start, definition);
      if (timer?.duration) return this.refuse(start, 'a start timer needs a date or a cycle, not a duration');
      if (timer?.at && !/^\d{4}-\d{2}-\d{2}/.test(timer.at)) {
        return this.refuse(start, 'the date of a start timer must be written out, not computed');
      }
      return timer;
    });
    return triggers?.every((trigger) => trigger) ? triggers as APLStartTrigger[] : undefined;
  }

  /** The event definitions of a catching event, or undefined when it combines or shares them. */
  private unlessShared(event: XmlElement): XmlElement[] | undefined {
    const definitions = eventDefinitions(event);
    if (definitions.some((definition) => definition.name === 'eventDefinitionRef')) {
      return this.refuse(event, 'write the event definition inside the event, not as a reference');
    }
    if (['true', '1'].includes(attribute(event, 'parallelMultiple') ?? '')) {
      return this.refuse(event, 'an event that waits for all its definitions is not supported');
    }
    return definitions;
  }

  /** A date, a duration or a cycle as APL writes it (the same rules as the engine); undefined once refused. */
  private timer(event: XmlElement, definition: XmlElement): Schedule | undefined {
    const read = (name: string): string | undefined => childOf(definition, name)?.text || undefined;
    const [duration, at, cycle] = [read('timeDuration'), read('timeDate'), read('timeCycle')];
    if ([duration, at, cycle].filter(Boolean).length !== 1) {
      return this.refuse(event, 'a timer needs exactly one duration, date or cycle');
    }
    if (duration) return { duration };
    const zone = attribute(definition, 'timezone', ABADA);
    const timezone = zone ? { timezone: zone } : {};
    if (at) return { at, ...timezone };
    if (cycle!.startsWith('R')) {
      const repetition = /^R(\d*)\/(?:([^/P][^/]*)\/)?(P[^/]+)$/.exec(cycle!);
      if (!repetition) return this.refuse(event, `the cycle "${cycle}" must be R/interval or R/start/interval`);
      const [, times, from, every] = repetition;
      return { every, ...(from ? { from } : {}), ...(times ? { times: Number(times) } : {}), ...timezone };
    }
    let fields = cycle!.split(/\s+/);
    if (fields.length === 7 && fields[6] === '*') fields = fields.slice(0, 6);
    if (fields.length === 6) {
      // Six fields start with the seconds, and Quartz numbers the days of the week from Sunday = 1.
      if (fields[0] !== '0') return this.refuse(event, `the cycle "${cycle}" must have 0 seconds`);
      if (/\d/.test(fields[5].replace(/#\d/g, ''))) {
        return this.refuse(event, `the cycle "${cycle}" numbers the days of the week: write MON, TUE and so on`);
      }
      fields = fields.slice(1);
    }
    if (fields.length !== 5) return this.refuse(event, `the cycle "${cycle}" is not a cron expression`);
    return { cron: fields.join(' '), ...timezone };
  }

  /** A send task, or a throwing or end event with one message; undefined once refused. */
  private messageSend(step: XmlElement, base: object, next: string | undefined): APLNode | undefined {
    const definitions = eventDefinitions(step);
    const source = step.name === 'sendTask' ? step : definitions[0];
    if (step.name !== 'sendTask' && (definitions.length !== 1 || source.name !== 'messageEventDefinition')) {
      return this.refuse(step, 'only one message can be thrown');
    }
    const directive = ['class', 'topic'].find((name) => attribute(source, name, CAMUNDA) !== undefined);
    if (directive) {
      return this.refuse(step, `camunda:${directive} is not supported on a message; use a service task`);
    }
    const message = this.referenced('message', attribute(source, 'messageRef'));
    if (!message) return this.refuse(step, 'needs a message with a name');
    const key = attribute(step, 'correlationKey', ABADA) || '${correlationKey}';
    const variables = listOf(attribute(step, 'messageVariables', ABADA));
    if (!variables.length) this.notes.push(`${label(step)} sends no variables: choose what the receiver gets.`);
    return {
      ...base,
      type: 'message-send',
      message,
      ...(key === 'none' ? {} : { correlation_key: key }),
      ...(variables.length ? { variables: Object.fromEntries(variables.map((name) => [name, `\${${name}}`])) } : {}),
      next,
    } as APLNode;
  }

  /** The event a catch event waits for, or undefined once refused. */
  private caught(event: XmlElement):
  Pick<APLEventGatewayChild, 'type' | 'message' | 'duration' | 'at' | 'cron' | 'timezone' | 'signal'> | undefined {
    const definitions = this.unlessShared(event);
    if (!definitions) return undefined;
    const definition = definitions[0];
    if (definitions.length === 1) {
      const message = this.referenced('message', attribute(definition, 'messageRef'));
      const signal = this.referenced('signal', attribute(definition, 'signalRef'));
      if (definition.name === 'messageEventDefinition' && message) return { type: 'message-catch', message };
      if (definition.name === 'signalEventDefinition' && signal) return { type: 'signal', signal };
      if (definition.name === 'timerEventDefinition') {
        const timer = this.timer(event, definition);
        if (timer?.every) return this.refuse(event, 'a repeating interval can only start a process');
        return timer && { type: 'timer', ...timer };
      }
    }
    return this.refuse(event, 'only a named message, a named signal or a timer can be waited for');
  }

  /** The name of a root message or signal. */
  private referenced(kind: 'message' | 'signal', ref: string | undefined): string | undefined {
    const local = ref?.split(':').pop();
    const declared = childrenOf(this.root, kind).find((element) => idOf(element) === ref || idOf(element) === local);
    return declared && attribute(declared, 'name');
  }

  private userTask(step: XmlElement, base: object, next: string | undefined): APLNode {
    const { groups, people } = this.assignment(step);
    if (people.length) {
      this.notes.push(`${label(step)} is assigned to ${people.join(', ')}. APL assigns tasks to groups: `
        + 'the name is imported as a group, replace it if no such group exists.');
    }
    if (!groups.length && !people.length) this.notes.push(`${label(step)} has nobody assigned: choose a group.`);
    const outcomes = listOf(attribute(step, 'outcomes', ABADA));
    const commented = listOf(attribute(step, 'commentRequired', ABADA));
    const sla = attribute(step, 'slaHours', ABADA);
    const escalateTo = listOf(attribute(step, 'escalateTo', ABADA));
    return {
      ...base,
      type: 'human-input',
      assignees: [...new Set([...groups, ...people])],
      formKey: attribute(step, 'formKey', CAMUNDA),
      ...(sla ? { sla_hours: Number(sla) } : {}),
      ...(escalateTo.length ? { escalate_to: escalateTo } : {}),
      ...this.boundaryRoutes(step),
      // BPMN routes on `<id>_outcome` with a gateway, so every outcome continues to it.
      ...(outcomes.length && next
        ? { outcomes: Object.fromEntries(outcomes.map((outcome) => [outcome,
          { next, ...(commented.includes(outcome) ? { comment: 'required' as const } : {}) }])) as Outcomes }
        : { next }),
    } as APLNode;
  }

  /** Groups and named people of a task, from the Abada, Camunda and standard BPMN notations. */
  private assignment(step: XmlElement): { groups: string[]; people: string[] } {
    const native = childOf(childOf(step, 'extensionElements'), 'assignment', ABADA);
    const nested = (list: string, item: string): string[] =>
      childrenOf(childOf(native, list, ABADA), item, ABADA).flatMap((entry) =>
        attribute(entry, 'expression') ?? attribute(entry, 'value') ?? []);
    const nativeAssignee = childOf(native, 'assignee', ABADA);
    const roles = [...childrenOf(step, 'potentialOwner'), ...childrenOf(step, 'humanPerformer')].map((role) =>
      childOf(childOf(role, 'resourceAssignmentExpression'), 'formalExpression')?.text ?? '');
    const ofKind = (kind: string): string[] =>
      roles.filter((role) => role.startsWith(`${kind}:`)).map((role) => role.slice(kind.length + 1).trim());
    roles.filter((role) => !/^(user|group):./.test(role)).forEach(() =>
      this.refuse(step, 'a standard BPMN assignment must be written user:<name> or group:<name>'));
    return {
      groups: [
        ...listOf(native && attribute(native, 'candidateGroups')), ...nested('candidateGroups', 'group'),
        ...listOf(attribute(step, 'candidateGroups', CAMUNDA)), ...ofKind('group'),
      ],
      people: [
        ...listOf(native && attribute(native, 'assignee')),
        ...listOf(nativeAssignee && (attribute(nativeAssignee, 'expression') ?? attribute(nativeAssignee, 'value'))),
        ...listOf(native && attribute(native, 'candidateUsers')), ...nested('candidateUsers', 'user'),
        ...listOf(attribute(step, 'assignee', CAMUNDA)), ...listOf(attribute(step, 'candidateUsers', CAMUNDA)),
        ...ofKind('user'),
      ],
    };
  }

  private serviceTask(step: XmlElement, base: object, next: string | undefined): APLNode | undefined {
    const topic = attribute(step, 'topic', CAMUNDA) ?? attribute(step, 'topic', ABADA);
    if (attribute(step, 'class', CAMUNDA)) {
      return this.refuse(step, 'camunda:class runs Java code inside the engine; use an external task (camunda:topic)');
    }
    const properties = new Map(childrenOf(childOf(childOf(step, 'extensionElements'), 'properties', CAMUNDA),
      'property', CAMUNDA).map((property) => [attribute(property, 'name'), attribute(property, 'value')]));
    if (topic === 'abada:dmn') {
      // Legacy pre-Phase-2 documents: a decision table as an external service task.
      return { ...base, type: 'decision-table', decisionKey: properties.get('decisionKey'),
        hitPolicy: (properties.get('hitPolicy') as APLHitPolicy) || 'FIRST', next } as APLNode;
    }
    const routes = this.boundaryRoutes(step);
    if (topic === 'abada:agent') {
      const threshold = properties.get('confidence_threshold');
      return { ...base, type: 'agent', model: properties.get('model') || getDefaultAgentModel(),
        prompt: properties.get('prompt'), confidence_threshold: threshold ? Number(threshold) : undefined,
        ...routes, next } as APLNode;
    }
    if (!topic) this.notes.push(`${label(step)} has no topic: choose the service that does the work.`);
    return { ...base, type: 'engine-task', service: topic ?? '', ...routes, next } as APLNode;
  }

  /** Interrupting timer and error boundary events become `on_timeout` and `on_error`. */
  private boundaryRoutes(step: XmlElement): { on_timeout?: OnTimeout; on_error?: APLOnError } {
    let timeout: OnTimeout | undefined;
    const errors: { code?: string; then: string }[] = [];
    this.boundaries.filter((boundary) => attribute(boundary, 'attachedToRef') === idOf(step)).forEach((boundary) => {
      const definitions = eventDefinitions(boundary);
      const definition = definitions[0];
      const outgoing = this.outgoing(boundary);
      const after = childOf(definition, 'timeDuration')?.text;
      const isError = definition?.name === 'errorEventDefinition';
      if (definitions.length !== 1 || !(isError || (definition.name === 'timerEventDefinition' && after))) {
        this.refuse(boundary, 'only a timer with a duration or an error can interrupt a step');
      } else if (attribute(boundary, 'cancelActivity') === 'false') {
        this.refuse(boundary, 'non-interrupting boundary events are not supported');
      } else if (outgoing.length !== 1) {
        this.refuse(boundary, 'exactly one outgoing flow is required');
      } else if (isError) {
        const ref = attribute(definition, 'errorRef');
        const error = childrenOf(this.root, 'error').find((candidate) => idOf(candidate) === ref);
        const code = error && attribute(error, 'errorCode');
        errors.push({ ...(code ? { code } : {}), then: this.target(outgoing[0]) });
      } else if (timeout) {
        this.refuse(boundary, 'a step has at most one timer');
      } else {
        timeout = { after: after!, then: this.target(outgoing[0]) };
      }
    });
    // Rules with a code are matched before the catch-all.
    errors.sort((a, b) => Number(!a.code) - Number(!b.code));
    return {
      ...(timeout ? { on_timeout: timeout } : {}),
      ...(errors.length ? { on_error: errors.length === 1 && !errors[0].code ? errors[0].then : errors } : {}),
    };
  }

  /** Boundary events can only sit on the steps that carry their routes. */
  checkBoundaryOwners(nodes: APLNode[]): void {
    const carriers = new Set(nodes.filter((node) => ['human-input', 'engine-task', 'agent'].includes(node.type))
      .map((node) => node.id));
    const refused = new Set(this.steps.map(idOf).filter((id) => !nodes.some((node) => node.id === this.id(id))));
    this.boundaries.forEach((boundary) => {
      const owner = attribute(boundary, 'attachedToRef') ?? '';
      // A refused or unsupported owner is already reported.
      if (this.ids.has(owner) && !refused.has(owner) && !carriers.has(this.id(owner))) {
        this.refuse(boundary, 'boundary events are supported on user tasks and external tasks only');
      }
    });
  }

  /** Native decision table: a businessRuleTask with an abada:decisionTable extension. */
  private decisionTable(step: XmlElement, base: object, next: string | undefined): APLNode | undefined {
    const table = childOf(childOf(step, 'extensionElements'), 'decisionTable', ABADA);
    if (!table) return this.refuse(step, 'an abada:decisionTable extension is required');
    const inputs = normalizeTableInputs(childrenOf(table, 'input', ABADA).map((input) => ({
      name: attribute(input, 'name') ?? '', expr: attribute(input, 'expr'),
    })));
    const rules = childrenOf(table, 'rule', ABADA).map((rule) => {
      const outputs = Object.fromEntries(childrenOf(rule, 'output', ABADA).map((output) =>
        [attribute(output, 'name') ?? '', coerceValue(attribute(output, 'value') ?? '')]));
      return (attribute(rule, 'otherwise') === 'true'
        ? { otherwise: true, then: outputs }
        : { when: attribute(rule, 'when'), then: outputs }) as APLDecisionTableRule;
    });
    return {
      ...base,
      type: 'decision-table',
      decisionKey: attribute(table, 'decisionKey'),
      hitPolicy: (attribute(table, 'hitPolicy') as APLHitPolicy) || 'FIRST',
      inputs: inputs.map((input) => ({ name: input.name, expr: input.expr })),
      rules,
      next,
    } as APLNode;
  }

  /** N competing catch events: the first to fire wins and the engine cancels the others. */
  private eventGateway(gateway: XmlElement, base: object): APLNode | undefined {
    const children = this.outgoing(gateway).map((flow) => {
      const target = attribute(flow, 'targetRef');
      return this.steps.find((step) => idOf(step) === target);
    });
    if (children.length < 2 || children.some((child) => child?.name !== 'intermediateCatchEvent')) {
      return this.refuse(gateway, 'at least two flows are required, each to a message, signal or timer catch event');
    }
    const events = (children as XmlElement[]).flatMap((child): APLEventGatewayChild[] => {
      const caught = this.caught(child);
      const next = this.next(child);
      const incoming = this.flows.filter((flow) => attribute(flow, 'targetRef') === idOf(child));
      if (incoming.length > 1) this.refuse(child, 'an event after an event-based gateway has one incoming flow');
      if (!next) this.refuse(child, 'an event after an event-based gateway needs an outgoing flow');
      return caught && next ? [{ ...caught, description: nameOf(child), next }] : [];
    });
    return { ...base, type: 'event-gateway', events } as APLNode;
  }

  /** One rule per outgoing flow of an exclusive or inclusive gateway, the default flow last. */
  private rules(gateway: XmlElement): { if?: string; else?: string; then: string }[] {
    const outgoing = this.outgoing(gateway);
    if (outgoing.length === 1 && !childOf(outgoing[0], 'conditionExpression')) {
      const then = this.target(outgoing[0]);
      return [{ else: then, then }];
    }
    const defaultFlow = outgoing.find((flow) => idOf(flow) === attribute(gateway, 'default'));
    if (gateway.name === 'exclusiveGateway' && !defaultFlow && outgoing.length > 1) {
      this.notes.push(`${label(gateway)} has no default flow: in APL its last rule is followed when no condition matches.`);
    }
    return [...outgoing.filter((flow) => flow !== defaultFlow), ...(defaultFlow ? [defaultFlow] : [])].map((flow) => {
      const then = this.target(flow);
      if (flow === defaultFlow) return { else: then, then };
      const condition = childOf(flow, 'conditionExpression')?.text;
      if (!condition) this.refuse(flow, `add a condition, or make it the default flow of ${label(gateway)}`);
      return { if: condition, then };
    });
  }
}

/**
 * Imports BPMN 2.0 XML as APL. Whatever the document declares is either
 * converted, listed in `notes`, or refused with a {@link BpmnImportError} that
 * names it: nothing is dropped silently.
 */
export function importBPMN(xml: string): BpmnImport {
  const root = parseXml(xml);
  if (!root) throw new BpmnImportError('This file is not valid XML.');
  if (root.name !== 'definitions' || root.namespace !== BPMN) {
    throw new BpmnImportError('This is not a BPMN 2.0 file.');
  }
  const isStep = (element: XmlElement): boolean =>
    element.namespace === BPMN && !STRUCTURE.has(element.name) && !DESCRIPTIVE[element.name];
  const processes = childrenOf(root, 'process').filter((process) => process.children.some(isStep));
  if (!processes.length) throw new BpmnImportError('This BPMN file has no process to import.');

  const importer = new ProcessImporter(root, processes[0]);
  const apl = importer.run();
  importer.checkBoundaryOwners(apl.flow.nodes);
  const problems = [
    ...processes.slice(1).map((process) =>
      `${label(process)}: the file has ${processes.length} processes; import each one from its own file`),
    ...importer.problems,
  ];
  if (problems.length) {
    throw new BpmnImportError(`This BPMN file uses ${plural(problems.length, 'construct')} Abada cannot import yet:`,
      problems);
  }
  return { apl, notes: importer.notes };
}

/** {@link importBPMN} without its notes. */
export const transpileBPMNToAPL = (xml: string): APLDocument => importBPMN(xml).apl;
