import { parse, type CstElement, type CstNode, type IToken } from 'java-parser';

export interface CstSpan {
  startLine: number;
  startColumn: number;
  endLine: number;
  endColumn: number;
  startOffset: number;
  endOffset: number;
}

export interface ParsedSyntaxError {
  message: string;
  lineNumber: number;
  column: number;
  endLineNumber: number;
  endColumn: number;
}

export interface ParsedImport {
  fqn: string;
  isWildcard: boolean;
  isStatic: boolean;
}

export interface ParsedTypeRef {
  rawText: string;
  baseName: string;
  typeArguments: ParsedTypeRef[];
}

export interface ParsedAnnotation {
  name: string;
  lineNumber: number;
  column: number;
  attributes: Record<string, string>;
  nestedAnnotations: Record<string, ParsedAnnotation>;
  classLiterals: string[];
  rawText: string;
}

export interface ParsedParameter {
  name: string;
  type: ParsedTypeRef;
  lineNumber: number;
}

export interface ParsedMethod {
  name: string;
  isConstructor: boolean;
  modifiers: string[];
  annotations: ParsedAnnotation[];
  returnType: ParsedTypeRef | null;
  parameters: ParsedParameter[];
  lineNumber: number;
  endLineNumber: number;
  bodyStartOffset: number;
  bodyEndOffset: number;
  bodyText: string;
  bodyCst: CstNode | null;
}

export interface ParsedField {
  name: string;
  type: ParsedTypeRef;
  modifiers: string[];
  annotations: ParsedAnnotation[];
  lineNumber: number;
  initializerText: string | null;
}

export type ClassKind = 'class' | 'interface' | 'enum' | 'record' | 'annotation';

export interface ParsedClass {
  name: string;
  qualifiedName: string;
  kind: ClassKind;
  modifiers: string[];
  isStatic: boolean;
  isAbstract: boolean;
  isNested: boolean;
  enclosingClassQName: string | null;
  annotations: ParsedAnnotation[];
  superClass: ParsedTypeRef | null;
  interfaces: ParsedTypeRef[];
  fields: ParsedField[];
  methods: ParsedMethod[];
  constructors: ParsedMethod[];
  nestedClasses: ParsedClass[];
  lineNumber: number;
  nameLineNumber: number;
  nameColumn: number;
  endLineNumber: number;
  filePath: string;
}

export interface ParsedFile {
  filePath: string;
  sourceText: string;
  packageName: string;
  imports: ParsedImport[];
  classes: ParsedClass[];
  syntaxErrors: ParsedSyntaxError[];
}

export function isCstNode(el: CstElement): el is CstNode {
  return 'children' in el;
}

export function isToken(el: CstElement): el is IToken {
  return 'image' in el;
}

export function collectTokens(node: CstElement, out: IToken[] = []): IToken[] {
  if (isToken(node)) {
    out.push(node);
    return out;
  }
  for (const key of Object.keys(node.children)) {
    const arr = node.children[key];
    if (!arr) continue;
    for (const child of arr) {
      collectTokens(child, out);
    }
  }
  return out;
}

export function getSpan(node: CstElement): CstSpan | null {
  if (isToken(node)) {
    return {
      startLine: node.startLine ?? 1,
      startColumn: node.startColumn ?? 1,
      endLine: node.endLine ?? node.startLine ?? 1,
      endColumn: node.endColumn ?? node.startColumn ?? 1,
      startOffset: node.startOffset,
      endOffset: node.endOffset ?? node.startOffset,
    };
  }
  if (node.location && node.location.startOffset !== undefined && node.location.endOffset !== undefined) {
    return {
      startLine: node.location.startLine ?? 1,
      startColumn: node.location.startColumn ?? 1,
      endLine: node.location.endLine ?? node.location.startLine ?? 1,
      endColumn: node.location.endColumn ?? node.location.startColumn ?? 1,
      startOffset: node.location.startOffset,
      endOffset: node.location.endOffset,
    };
  }
  const tokens = collectTokens(node);
  if (tokens.length === 0) return null;
  tokens.sort((a, b) => a.startOffset - b.startOffset);
  const first = tokens[0];
  const last = tokens[tokens.length - 1];
  return {
    startLine: first.startLine ?? 1,
    startColumn: first.startColumn ?? 1,
    endLine: last.endLine ?? last.startLine ?? 1,
    endColumn: last.endColumn ?? last.startColumn ?? 1,
    startOffset: first.startOffset,
    endOffset: last.endOffset ?? last.startOffset,
  };
}

export function getSourceSlice(node: CstElement, sourceText: string): string {
  const span = getSpan(node);
  if (!span) return '';
  return sourceText.slice(span.startOffset, span.endOffset + 1);
}

export function findDescendants(node: CstNode, ruleName: string, out: CstNode[] = []): CstNode[] {
  for (const key of Object.keys(node.children)) {
    const arr = node.children[key];
    if (!arr) continue;
    for (const child of arr) {
      if (isCstNode(child)) {
        if (child.name === ruleName) {
          out.push(child);
        }
        findDescendants(child, ruleName, out);
      }
    }
  }
  return out;
}

export function firstChildNode(node: CstNode | undefined, key: string): CstNode | undefined {
  const arr = node?.children[key];
  if (!arr || arr.length === 0) return undefined;
  return isCstNode(arr[0]) ? arr[0] : undefined;
}

export function childNodes(node: CstNode | undefined, key: string): CstNode[] {
  const arr = node?.children[key];
  if (!arr) return [];
  return arr.filter(isCstNode);
}

export function childTokens(node: CstNode | undefined, key: string): IToken[] {
  const arr = node?.children[key];
  if (!arr) return [];
  return arr.filter(isToken);
}

function stripQuotes(raw: string): string {
  const t = raw.trim();
  if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) {
    return t.slice(1, -1);
  }
  return t;
}

function extractClassLiteralsFromNode(node: CstElement, sourceText: string): string[] {
  const text = getSourceSlice(node, sourceText);
  const matches: string[] = [];
  const regex = /([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\b/g;
  let m: RegExpExecArray | null;
  while ((m = regex.exec(text)) !== null) {
    matches.push(m[1]);
  }
  return matches;
}

function parseAnnotationNode(annNode: CstNode, sourceText: string): ParsedAnnotation | null {
  const span = getSpan(annNode);
  const rawText = getSourceSlice(annNode, sourceText);
  const typeNameNode = firstChildNode(annNode, 'typeName');
  const name = typeNameNode ? getSourceSlice(typeNameNode, sourceText).replace(/\s+/g, '') : '';
  if (!name) return null;

  const attributes: Record<string, string> = {};
  const nestedAnnotations: Record<string, ParsedAnnotation> = {};
  const classLiterals = extractClassLiteralsFromNode(annNode, sourceText);

  const pairList = firstChildNode(annNode, 'elementValuePairList');
  if (pairList) {
    for (const pair of childNodes(pairList, 'elementValuePair')) {
      const idToken = childTokens(pair, 'Identifier')[0];
      const valNode = firstChildNode(pair, 'elementValue');
      if (idToken && valNode) {
        const key = idToken.image;
        attributes[key] = getSourceSlice(valNode, sourceText).trim();
        const nestedAnn = findDescendants(valNode, 'annotation')[0];
        if (nestedAnn) {
          const parsedNested = parseAnnotationNode(nestedAnn, sourceText);
          if (parsedNested) {
            nestedAnnotations[key] = parsedNested;
          }
        }
      }
    }
  } else {
    const singleVal = firstChildNode(annNode, 'elementValue');
    if (singleVal) {
      attributes['value'] = getSourceSlice(singleVal, sourceText).trim();
      const nestedAnn = findDescendants(singleVal, 'annotation')[0];
      if (nestedAnn) {
        const parsedNested = parseAnnotationNode(nestedAnn, sourceText);
        if (parsedNested) {
          nestedAnnotations['value'] = parsedNested;
        }
      }
    }
  }

  return {
    name,
    lineNumber: span?.startLine ?? 1,
    column: span?.startColumn ?? 1,
    attributes,
    nestedAnnotations,
    classLiterals,
    rawText,
  };
}

export function extractAnnotationsFromModifiers(modifierNodes: CstNode[], sourceText: string): {
  modifiers: string[];
  annotations: ParsedAnnotation[];
} {
  const modifiers: string[] = [];
  const annotations: ParsedAnnotation[] = [];

  for (const mod of modifierNodes) {
    const ann = firstChildNode(mod, 'annotation');
    if (ann) {
      const parsed = parseAnnotationNode(ann, sourceText);
      if (parsed) annotations.push(parsed);
    } else {
      const tokens = collectTokens(mod);
      for (const tok of tokens) {
        modifiers.push(tok.image);
      }
    }
  }

  return { modifiers, annotations };
}

export function parseTypeRef(typeNode: CstElement, sourceText: string): ParsedTypeRef {
  const rawText = getSourceSlice(typeNode, sourceText).trim();
  return parseTypeRefFromString(rawText);
}

export function parseTypeRefFromString(raw: string): ParsedTypeRef {
  const trimmed = raw.trim();
  const ltIdx = trimmed.indexOf('<');
  if (ltIdx === -1) {
    return {
      rawText: trimmed,
      baseName: trimmed.replace(/\[\]$/, '').trim(),
      typeArguments: [],
    };
  }
  const gtIdx = trimmed.lastIndexOf('>');
  const baseName = trimmed.slice(0, ltIdx).trim();
  const inner = gtIdx > ltIdx ? trimmed.slice(ltIdx + 1, gtIdx) : trimmed.slice(ltIdx + 1);
  const args = splitTopLevelGenericArgs(inner).map((a) => parseTypeRefFromString(a));
  return {
    rawText: trimmed,
    baseName,
    typeArguments: args,
  };
}

function splitTopLevelGenericArgs(inner: string): string[] {
  const parts: string[] = [];
  let depth = 0;
  let current = '';
  for (let i = 0; i < inner.length; i++) {
    const ch = inner[i];
    if (ch === '<') depth++;
    else if (ch === '>') depth = Math.max(0, depth - 1);
    if (ch === ',' && depth === 0) {
      if (current.trim()) parts.push(current.trim());
      current = '';
    } else {
      current += ch;
    }
  }
  if (current.trim()) parts.push(current.trim());
  return parts;
}

function parseFormalParameters(paramListNode: CstNode | undefined, sourceText: string): ParsedParameter[] {
  if (!paramListNode) return [];
  const params: ParsedParameter[] = [];
  for (const fp of childNodes(paramListNode, 'formalParameter')) {
    const varParam = firstChildNode(fp, 'variableParaRegularParameter');
    const arityParam = firstChildNode(fp, 'variableArityParameter');
    const target = varParam ?? arityParam;
    if (!target) continue;
    const typeNode = firstChildNode(target, 'unannType') ?? firstChildNode(target, 'unannReferenceType');
    const varId = firstChildNode(target, 'variableDeclaratorId');
    const idTok = childTokens(varId, 'Identifier')[0];
    if (typeNode && idTok) {
      params.push({
        name: idTok.image,
        type: parseTypeRef(typeNode, sourceText),
        lineNumber: idTok.startLine ?? 1,
      });
    }
  }
  return params;
}

function parseMethodDeclaration(methodDecl: CstNode, sourceText: string): ParsedMethod | null {
  const header = firstChildNode(methodDecl, 'methodHeader');
  const body = firstChildNode(methodDecl, 'methodBody');
  if (!header) return null;

  const { modifiers, annotations } = extractAnnotationsFromModifiers(
    childNodes(methodDecl, 'methodModifier'),
    sourceText
  );

  const resultNode = firstChildNode(header, 'result');
  let returnType: ParsedTypeRef | null = null;
  if (resultNode) {
    const unann = firstChildNode(resultNode, 'unannType');
    if (unann) {
      returnType = parseTypeRef(unann, sourceText);
    } else {
      returnType = { rawText: 'void', baseName: 'void', typeArguments: [] };
    }
  }

  const declarator = firstChildNode(header, 'methodDeclarator');
  const nameTok = childTokens(declarator, 'Identifier')[0];
  if (!nameTok) return null;

  const paramList = firstChildNode(declarator, 'formalParameterList');
  const parameters = parseFormalParameters(paramList, sourceText);

  const declSpan = getSpan(methodDecl);
  const bodyBlock = body ? firstChildNode(body, 'block') : undefined;
  const bodySpan = bodyBlock ? getSpan(bodyBlock) : body ? getSpan(body) : null;

  return {
    name: nameTok.image,
    isConstructor: false,
    modifiers,
    annotations,
    returnType,
    parameters,
    lineNumber: nameTok.startLine ?? declSpan?.startLine ?? 1,
    endLineNumber: declSpan?.endLine ?? nameTok.startLine ?? 1,
    bodyStartOffset: bodySpan?.startOffset ?? 0,
    bodyEndOffset: bodySpan?.endOffset ?? 0,
    bodyText: bodyBlock ? getSourceSlice(bodyBlock, sourceText) : '',
    bodyCst: bodyBlock ?? null,
  };
}

function parseConstructorDeclaration(ctorDecl: CstNode, sourceText: string): ParsedMethod | null {
  const { modifiers, annotations } = extractAnnotationsFromModifiers(
    childNodes(ctorDecl, 'constructorModifier'),
    sourceText
  );
  const declarator = firstChildNode(ctorDecl, 'constructorDeclarator');
  const simpleTypeName = firstChildNode(declarator, 'simpleTypeName');
  const typeIdNode = firstChildNode(simpleTypeName, 'typeIdentifier');
  const nameTok = childTokens(typeIdNode, 'Identifier')[0] ?? childTokens(simpleTypeName, 'Identifier')[0];
  if (!nameTok) return null;

  const paramList = firstChildNode(declarator, 'formalParameterList');
  const parameters = parseFormalParameters(paramList, sourceText);
  const declSpan = getSpan(ctorDecl);
  const body = firstChildNode(ctorDecl, 'constructorBody');
  const bodySpan = body ? getSpan(body) : null;

  return {
    name: nameTok.image,
    isConstructor: true,
    modifiers,
    annotations,
    returnType: null,
    parameters,
    lineNumber: nameTok.startLine ?? declSpan?.startLine ?? 1,
    endLineNumber: declSpan?.endLine ?? nameTok.startLine ?? 1,
    bodyStartOffset: bodySpan?.startOffset ?? 0,
    bodyEndOffset: bodySpan?.endOffset ?? 0,
    bodyText: body ? getSourceSlice(body, sourceText) : '',
    bodyCst: body ?? null,
  };
}

function parseFieldDeclaration(fieldDecl: CstNode, sourceText: string): ParsedField[] {
  const { modifiers, annotations } = extractAnnotationsFromModifiers(
    childNodes(fieldDecl, 'fieldModifier'),
    sourceText
  );
  const unannType = firstChildNode(fieldDecl, 'unannType');
  if (!unannType) return [];
  const type = parseTypeRef(unannType, sourceText);

  const fields: ParsedField[] = [];
  const varList = firstChildNode(fieldDecl, 'variableDeclaratorList');
  for (const vd of childNodes(varList, 'variableDeclarator')) {
    const idNode = firstChildNode(vd, 'variableDeclaratorId');
    const idTok = childTokens(idNode, 'Identifier')[0];
    if (!idTok) continue;
    const initNode = firstChildNode(vd, 'variableInitializer');
    fields.push({
      name: idTok.image,
      type,
      modifiers,
      annotations,
      lineNumber: idTok.startLine ?? 1,
      initializerText: initNode ? getSourceSlice(initNode, sourceText).trim() : null,
    });
  }
  return fields;
}

function parseTypeDeclarationNode(
  wrapperNode: CstNode,
  kind: ClassKind,
  packageName: string,
  enclosingClassQName: string | null,
  filePath: string,
  sourceText: string
): ParsedClass | null {
  let concrete: CstNode | undefined;
  let modifiersKey = 'classModifier';

  if (kind === 'class') {
    concrete = firstChildNode(wrapperNode, 'normalClassDeclaration');
    if (!concrete) {
      // Check enum or record nested inside classDeclaration
      const enumDecl = firstChildNode(wrapperNode, 'enumDeclaration');
      if (enumDecl) return parseTypeDeclarationNode(enumDecl, 'enum', packageName, enclosingClassQName, filePath, sourceText);
      const recordDecl = firstChildNode(wrapperNode, 'recordDeclaration');
      if (recordDecl) return parseTypeDeclarationNode(recordDecl, 'record', packageName, enclosingClassQName, filePath, sourceText);
      return null;
    }
  } else if (kind === 'interface') {
    concrete = firstChildNode(wrapperNode, 'normalInterfaceDeclaration');
    modifiersKey = 'interfaceModifier';
    if (!concrete) {
      const annDecl = firstChildNode(wrapperNode, 'annotationInterfaceDeclaration');
      if (annDecl) return parseTypeDeclarationNode(annDecl, 'annotation', packageName, enclosingClassQName, filePath, sourceText);
      return null;
    }
  } else if (kind === 'enum') {
    concrete = wrapperNode;
  } else if (kind === 'record') {
    concrete = wrapperNode;
  } else if (kind === 'annotation') {
    concrete = wrapperNode;
    modifiersKey = 'interfaceModifier';
  }

  if (!concrete) return null;

  // Modifiers can be on concrete OR wrapper depending on java-parser rule
  const modNodes = [
    ...childNodes(wrapperNode, modifiersKey),
    ...childNodes(concrete, modifiersKey),
  ];
  const { modifiers, annotations } = extractAnnotationsFromModifiers(modNodes, sourceText);

  const nameIdNode = firstChildNode(concrete, 'typeIdentifier');
  const nameTok = childTokens(nameIdNode, 'Identifier')[0] ?? childTokens(concrete, 'Identifier')[0];
  if (!nameTok) return null;

  const name = nameTok.image;
  const qualifiedName = enclosingClassQName
    ? `${enclosingClassQName}.${name}`
    : packageName
      ? `${packageName}.${name}`
      : name;

  const span = getSpan(concrete) ?? getSpan(wrapperNode);

  let superClass: ParsedTypeRef | null = null;
  const classExtends = firstChildNode(concrete, 'classExtends');
  if (classExtends) {
    const ct = firstChildNode(classExtends, 'classType');
    if (ct) superClass = parseTypeRef(ct, sourceText);
  }

  const interfaces: ParsedTypeRef[] = [];
  const classImpl = firstChildNode(concrete, 'classImplements');
  if (classImpl) {
    const itList = firstChildNode(classImpl, 'interfaceTypeList');
    for (const it of childNodes(itList, 'interfaceType')) {
      interfaces.push(parseTypeRef(it, sourceText));
    }
  }
  const ifaceExt = firstChildNode(concrete, 'interfaceExtends');
  if (ifaceExt) {
    const itList = firstChildNode(ifaceExt, 'interfaceTypeList');
    for (const it of childNodes(itList, 'interfaceType')) {
      interfaces.push(parseTypeRef(it, sourceText));
    }
  }

  const fields: ParsedField[] = [];
  const methods: ParsedMethod[] = [];
  const constructors: ParsedMethod[] = [];
  const nestedClasses: ParsedClass[] = [];

  const body =
    firstChildNode(concrete, 'classBody') ??
    firstChildNode(concrete, 'interfaceBody') ??
    firstChildNode(concrete, 'enumBody') ??
    firstChildNode(concrete, 'recordBody');

  if (body) {
    for (const bodyDecl of childNodes(body, 'classBodyDeclaration')) {
      const member = firstChildNode(bodyDecl, 'classMemberDeclaration');
      if (member) {
        const fieldDecl = firstChildNode(member, 'fieldDeclaration');
        if (fieldDecl) {
          fields.push(...parseFieldDeclaration(fieldDecl, sourceText));
        }
        const methodDecl = firstChildNode(member, 'methodDeclaration');
        if (methodDecl) {
          const parsedM = parseMethodDeclaration(methodDecl, sourceText);
          if (parsedM) methods.push(parsedM);
        }
        const nestedClass = firstChildNode(member, 'classDeclaration');
        if (nestedClass) {
          const nc = parseTypeDeclarationNode(nestedClass, 'class', packageName, qualifiedName, filePath, sourceText);
          if (nc) nestedClasses.push(nc);
        }
        const nestedIface = firstChildNode(member, 'interfaceDeclaration');
        if (nestedIface) {
          const ni = parseTypeDeclarationNode(nestedIface, 'interface', packageName, qualifiedName, filePath, sourceText);
          if (ni) nestedClasses.push(ni);
        }
      }

      const ctorDecl = firstChildNode(bodyDecl, 'constructorDeclaration');
      if (ctorDecl) {
        const parsedC = parseConstructorDeclaration(ctorDecl, sourceText);
        if (parsedC) constructors.push(parsedC);
      }
    }
  }

  return {
    name,
    qualifiedName,
    kind,
    modifiers,
    isStatic: modifiers.includes('static'),
    isAbstract: modifiers.includes('abstract'),
    isNested: enclosingClassQName !== null,
    enclosingClassQName,
    annotations,
    superClass,
    interfaces,
    fields,
    methods,
    constructors,
    nestedClasses,
    lineNumber: span?.startLine ?? nameTok.startLine ?? 1,
    nameLineNumber: nameTok.startLine ?? span?.startLine ?? 1,
    nameColumn: nameTok.startColumn ?? 1,
    endLineNumber: span?.endLine ?? nameTok.startLine ?? 1,
    filePath,
  };
}

export function flattenClasses(classes: ParsedClass[]): ParsedClass[] {
  const out: ParsedClass[] = [];
  for (const c of classes) {
    out.push(c);
    if (c.nestedClasses.length > 0) {
      out.push(...flattenClasses(c.nestedClasses));
    }
  }
  return out;
}

export function getAnnotationStringAttribute(ann: ParsedAnnotation, attrName = 'value'): string | null {
  const raw = ann.attributes[attrName];
  if (!raw) return null;
  const trimmed = raw.trim();
  if (trimmed.startsWith('"') && trimmed.endsWith('"') && trimmed.length >= 2) {
    return stripQuotes(trimmed);
  }
  return null;
}

export function parseJavaFile(filePath: string, sourceText: string): ParsedFile {
  const syntaxErrors: ParsedSyntaxError[] = [];
  let cst: CstNode | null = null;

  try {
    cst = parse(sourceText);
  } catch (err: unknown) {
    const e = err as { message?: string; token?: IToken };
    const line = e?.token?.startLine ?? 1;
    const col = e?.token?.startColumn ?? 1;
    syntaxErrors.push({
      message: e?.message ?? 'Java syntax error',
      lineNumber: line,
      column: col,
      endLineNumber: e?.token?.endLine ?? line,
      endColumn: e?.token?.endColumn ?? col + 1,
    });
    return {
      filePath,
      sourceText,
      packageName: extractPackageFallback(sourceText),
      imports: [],
      classes: [],
      syntaxErrors,
    };
  }

  const unit = firstChildNode(cst, 'ordinaryCompilationUnit');
  if (!unit) {
    return {
      filePath,
      sourceText,
      packageName: '',
      imports: [],
      classes: [],
      syntaxErrors,
    };
  }

  let packageName = '';
  const pkgDecl = firstChildNode(unit, 'packageDeclaration');
  if (pkgDecl) {
    const idTokens = childTokens(pkgDecl, 'Identifier');
    packageName = idTokens.map((t) => t.image).join('.');
  }

  const imports: ParsedImport[] = [];
  for (const impDecl of childNodes(unit, 'importDeclaration')) {
    const isStatic = childTokens(impDecl, 'Static').length > 0;
    const isWildcard = childTokens(impDecl, 'Asterisk').length > 0;
    const pkgOrType = firstChildNode(impDecl, 'packageOrTypeName');
    const fqn = pkgOrType ? getSourceSlice(pkgOrType, sourceText).replace(/\s+/g, '') : '';
    if (fqn) {
      imports.push({ fqn, isWildcard, isStatic });
    }
  }

  const classes: ParsedClass[] = [];
  for (const td of childNodes(unit, 'typeDeclaration')) {
    const cd = firstChildNode(td, 'classDeclaration');
    if (cd) {
      const parsed = parseTypeDeclarationNode(cd, 'class', packageName, null, filePath, sourceText);
      if (parsed) classes.push(parsed);
      continue;
    }
    const id = firstChildNode(td, 'interfaceDeclaration');
    if (id) {
      const parsed = parseTypeDeclarationNode(id, 'interface', packageName, null, filePath, sourceText);
      if (parsed) classes.push(parsed);
    }
  }

  return {
    filePath,
    sourceText,
    packageName,
    imports,
    classes,
    syntaxErrors,
  };
}

function extractPackageFallback(sourceText: string): string {
  const m = sourceText.match(/^\s*package\s+([A-Za-z0-9_.]+)\s*;/m);
  return m ? m[1] : '';
}
