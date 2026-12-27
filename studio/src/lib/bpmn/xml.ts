import { XMLParser, XMLValidator } from 'fast-xml-parser';

/** An XML attribute with its namespace resolved; unprefixed attributes have none. */
export interface XmlAttribute {
  namespace: string;
  name: string;
  value: string;
}

/** An XML element with its namespace resolved, so prefixes never matter to the reader. */
export interface XmlElement {
  namespace: string;
  name: string;
  attributes: XmlAttribute[];
  children: XmlElement[];
  text: string;
}

const ATTRIBUTES = ':@';
const TEXT = '#text';

type RawNode = Record<string, unknown>;

/** Splits `prefix:local`; the default namespace has an empty prefix. */
const split = (qualified: string): [string, string] => {
  const colon = qualified.indexOf(':');
  return colon < 0 ? ['', qualified] : [qualified.slice(0, colon), qualified.slice(colon + 1)];
};

const toElement = (raw: RawNode, tag: string, scope: Map<string, string>): XmlElement => {
  const rawAttributes = Object.entries((raw[ATTRIBUTES] ?? {}) as Record<string, string>);
  const inner = new Map(scope);
  rawAttributes.forEach(([key, value]) => {
    if (key === 'xmlns') inner.set('', value);
    else if (key.startsWith('xmlns:')) inner.set(key.slice(6), value);
  });
  const [prefix, name] = split(tag);
  const content = raw[tag] as RawNode[];
  return {
    namespace: inner.get(prefix) ?? '',
    name,
    attributes: rawAttributes
      .filter(([key]) => key !== 'xmlns' && !key.startsWith('xmlns:'))
      .map(([key, value]) => {
        const [attributePrefix, attributeName] = split(key);
        return { namespace: attributePrefix ? inner.get(attributePrefix) ?? '' : '', name: attributeName, value };
      }),
    children: elementsOf(content, inner),
    text: content.map((child) => (TEXT in child ? String(child[TEXT]) : '')).join('').trim(),
  };
};

const elementsOf = (nodes: RawNode[], scope: Map<string, string>): XmlElement[] =>
  nodes.flatMap((node) => {
    const tag = Object.keys(node).find((key) => key !== ATTRIBUTES);
    return !tag || tag === TEXT || tag.startsWith('?') ? [] : [toElement(node, tag, scope)];
  });

/** Parses XML into its root element, or returns undefined when it is not well formed. */
export function parseXml(source: string): XmlElement | undefined {
  if (XMLValidator.validate(source) !== true) return undefined;
  const parser = new XMLParser({
    preserveOrder: true,
    ignoreAttributes: false,
    attributeNamePrefix: '',
    parseTagValue: false,
    parseAttributeValue: false,
    trimValues: false,
    htmlEntities: true,
  });
  return elementsOf(parser.parse(source) as RawNode[], new Map())[0];
}

/** The value of an attribute, or undefined when it is absent or blank. */
export const attribute = (element: XmlElement, name: string, namespace = ''): string | undefined =>
  element.attributes.find((candidate) => candidate.name === name && candidate.namespace === namespace)
    ?.value.trim() || undefined;
