// Parse source with the same bundled parsers as the Web formatting and i18n checks.
const { readFileSync, readdirSync } = require('node:fs');
const { join } = require('node:path');
const babel = require('../frontend/web/node_modules/prettier/plugins/babel').parsers['babel-ts'];
const css = require('../frontend/web/node_modules/prettier/plugins/postcss').parsers.css;

const findings = [];
const normalize = (value) =>
  value
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .trim()
    .replace(/\s+/g, ' ')
    .replace(/\s*([,=>])\s*/g, '$1')
    .replace(/\(\s+/g, '(')
    .replace(/\s+\)/g, ')');
const hex = /#(?:[\da-f]{3,4}|[\da-f]{6}|[\da-f]{8})\b/gi;
const dimensions = /(?<![\w.-])(\d*\.?\d+(?:e[+-]?\d+)?)(px|rem|em|pt|pc|mm|cm|in|q|%)(?![\w-])/gi;

function declaration(prop, value) {
  // A viewport/percentage formula, measured line, or intrinsic size is layout.
  if (prop === 'height') {
    if (/\d(?:%|[dls]?v[wh]|lh)|^calc\(.*var\(--[\w-]+\)/i.test(value)) return false;
    return [...value.matchAll(dimensions)].some(([, n, unit]) => +n && !['em', '%'].includes(unit));
  }
  if (/^border-(?:[\w-]+-)?radius$/.test(prop)) {
    if (value === '50%' || /^calc\(var\(--[\w-]+\) - [\d.]+px\)$/.test(value)) return false;
    return [...value.matchAll(dimensions)].some(([, n]) => +n);
  }
  if (/^transition(?:-duration|-delay|-timing-function)?$/.test(prop)) {
    if (/^(none|initial|unset|inherit|revert|0m?s)$/.test(value)) return false;
    return (
      !value.includes('var(') ||
      /\dm?s\b|\b(ease|linear|cubic-bezier|steps)\b/.test(value.replace(/var\(--[\w-]+\)/g, ''))
    );
  }
  if (prop === 'filter' && /\bbrightness\s*\(/i.test(value)) return true;
  return false;
}

function stylesheet(file, source) {
  function visit(node, scope) {
    if (node.type === 'css-rule') {
      const selectors = node.selector.nodes?.map(({ source: range }) =>
        normalize(source.slice(range.startOffset, range.endOffset)),
      );
      const joined = selectors?.sort().join(',') ?? normalize(node.raws.selector);
      scope.push(joined);
      if (
        /:hover\b/i.test(joined) &&
        !scope.some((s) => /^@media\b/i.test(s) && /\bhover\s*:\s*hover\b/i.test(s))
      ) {
        findings.push([file, node.source.start.line, 'ungated :hover @ ' + scope.join(' ')]);
      }
    }
    if (node.type === 'css-atrule' && ['media', 'container'].includes(node.name))
      scope.push('@' + node.name + ' ' + normalize(node.raws.params));
    if (node.type === 'css-decl') {
      const prop = node.prop.toLowerCase();
      const value = normalize(node.raws.value).replace(/url\([^)]*\)|"[^"]*"|'[^']*'/gi, '');
      const emit = (rule) =>
        findings.push([file, node.source.start.line, rule + ' @ ' + scope.join(' ')]);
      if (declaration(prop, value)) emit(prop + ': ' + value);
      if (file !== 'ui/tokens.css' || !prop.startsWith('--')) {
        for (const color of value.match(hex) ?? []) emit(prop + ': ' + color);
      }
    }
    for (const child of node.nodes ?? []) visit(child, [...scope]);
  }
  visit(css.parse(source, { filepath: file }), []);
}

function script(file, source) {
  const ast = babel.parse(source, { filepath: file });
  const openers = new Set(['openModalDialog']);
  const code = (node) =>
    normalize(source.slice(node.start, node.end)).replace(/\s*([{}:])\s*/g, '$1');
  function visit(node, scope, parent) {
    if (node.type === 'FunctionDeclaration') scope = node.id?.name ?? scope;
    if (node.type === 'VariableDeclarator' && node.init?.type === 'ArrowFunctionExpression')
      scope = node.id.name ?? scope;
    const emit = (rule) =>
      findings.push([file, node.loc.start.line, scope ? rule + ' @ ' + scope : rule]);
    if (node.type === 'ImportSpecifier' && node.imported.name === 'openModalDialog')
      openers.add(node.local.name);
    const shell = file === 'ui/overlays.tsx' && scope === 'ModalShell';
    if (node.type === 'JSXOpeningElement') {
      const tag = node.name.name;
      if (tag === 'select' || (tag === 'dialog' && !shell)) {
        const key = node.attributes.find((a) =>
          ['ref', 'value', 'name', 'id'].includes(a.name?.name),
        );
        emit('<' + tag + '>' + (key ? ' ' + code(key) : ''));
      }
    }
    if (node.type === 'CallExpression' || node.type === 'OptionalCallExpression') {
      const callee = node.callee.property ?? node.callee;
      const name = callee.name ?? callee.value;
      const target = node.arguments[0];
      if (!shell && openers.has(name))
        emit('openModalDialog(' + (target ? code(target) : '') + ')');
      if (!shell && name === 'showModal') emit('showModal()');
      if (name === 'createElement' && ['select', 'dialog'].includes(target?.value))
        emit('createElement(' + target.value + ')');
    }
    // Cover styles passed through variables as well as style={{...}} and .style.x assignments.
    if (node.type === 'ObjectProperty') style(node.key.name ?? node.key.value, node.value, emit);
    if (node.type === 'JSXAttribute' && node.name.name === 'transition')
      style('transition', node.value?.expression, emit);
    if (node.type === 'AssignmentExpression' && node.left.object?.property?.name === 'style')
      style(node.left.property.name, node.right, emit);
    if (node.type === 'StringLiteral' || node.type === 'TemplateElement') {
      const value = node.value.raw ?? node.value;
      const selector = ['querySelector', 'querySelectorAll', 'matches', 'closest'].includes(
        parent.callee?.property?.name,
      );
      if (!['href', 'id'].includes(parent.name?.name) && !selector) {
        for (const color of value.replace(/url\([^)]*\)/gi, '').match(hex) ?? [])
          emit('color: ' + color);
      }
      for (const [, key, raw] of value.matchAll(
        /(?<![\w-])(h|rounded|duration|transition)-\[([^\]]+)\]/g,
      )) {
        const prop = {
          h: 'height',
          rounded: 'border-radius',
          duration: 'transition-duration',
          transition: 'transition',
        }[key];
        if (declaration(prop, raw)) emit(prop + ': ' + raw);
      }
    }
    for (const child of Object.values(node)) {
      if (Array.isArray(child)) {
        for (const item of child) if (item?.type) visit(item, scope, node);
      } else if (child?.type) visit(child, scope, node);
    }
  }
  function style(key, value, emit) {
    if (typeof key !== 'string' || !value) return;
    const prop = key.replace(/[A-Z]/g, (c) => '-' + c.toLowerCase());
    if (value.type === 'ConditionalExpression') {
      style(key, value.consequent, emit);
      style(key, value.alternate, emit);
    } else if (prop === 'transition' && value.type === 'ObjectExpression') {
      if (file !== 'ui/motion.ts') emit('transition: ' + code(value));
    } else {
      let raw = value.value;
      if (value.type === 'NumericLiteral') raw += 'px';
      if (value.type === 'TemplateLiteral' && !value.expressions.length)
        raw = value.quasis[0].value.cooked;
      if (typeof raw === 'string' && declaration(prop, raw)) emit(prop + ': ' + normalize(raw));
    }
  }
  visit(ast, '');
}

const directory = process.argv[2];
for (const file of readdirSync(directory, { recursive: true }).sort()) {
  if (
    !/\.(?:[jt]sx?|css)$/.test(file) ||
    /\.(?:test|spec|d)\.[jt]sx?$|(?:^|\/)__tests__\//.test(file)
  )
    continue;
  const source = readFileSync(join(directory, file), 'utf8');
  if (file.endsWith('.css')) stylesheet(file, source);
  else script(file, source);
}
process.stdout.write(JSON.stringify(findings));
