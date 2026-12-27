import { describe, expect, it } from 'vitest';
import invoiceReminder from '../../../../engine/src/test/resources/apl/invoice-reminder.apl.yaml?raw';
import orderShop from '../../../../engine/src/test/resources/apl/order-shop.apl.yaml?raw';
import orderWarehouse from '../../../../engine/src/test/resources/apl/order-warehouse.apl.yaml?raw';
import { aplToWorkflow, parseAPLYaml, stringifyAPLYaml, workflowToAPL } from './parser';

/** What the engine reads: positions and generated names are Studio's own. */
const meaning = (yaml: string) => parseAPLYaml(yaml).flow.nodes.map((node) => {
  const { ui: _ui, name: _name, ...rest } = node as unknown as Record<string, unknown>;
  const events = (rest.events as Record<string, unknown>[] | undefined)?.map(({ name: _child, ...event }) => event);
  return JSON.parse(JSON.stringify(events ? { ...rest, events } : rest));
});

describe('messages, automatic starts and dated timers', () => {
  it.each([
    ['order-shop', orderShop],
    ['order-warehouse', orderWarehouse],
    ['invoice-reminder', invoiceReminder],
  ])('%s comes back from the canvas unchanged', (_name, source) => {
    const saved = stringifyAPLYaml(workflowToAPL(aplToWorkflow(parseAPLYaml(source))));
    expect(meaning(saved)).toEqual(meaning(source));
  });
});
