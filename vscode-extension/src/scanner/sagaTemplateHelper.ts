import { StackSagaConstants } from '../constants/stackSagaConstants.js';
import { TemplateUsageKind } from '../model/domainModel.js';
import { ParsedClass, ParsedFile, ParsedMethod } from '../parser/javaAstParser.js';
import { TypeResolver } from '../parser/typeResolver.js';

export interface DiscoveredTemplateCall {
  enclosingClass: ParsedClass;
  enclosingMethodName: string | null;
  usageKind: TemplateUsageKind;
  startExecutorRaw: string | null;
  startExecutorQName: string | null;
  filePath: string;
  lineNumber: number;
}

export interface DiscoveredTemplateField {
  enclosingClass: ParsedClass;
  domainQName: string;
  filePath: string;
  lineNumber: number;
  hasCalls: boolean;
}

function getBodyStartLine(sourceText: string, bodyStartOffset: number): number {
  if (bodyStartOffset <= 0) return 1;
  return sourceText.slice(0, bodyStartOffset).split('\n').length;
}

function findStatementEnd(text: string, startIdx: number): number {
  let parenDepth = 0;
  let braceDepth = 0;
  let inString = false;
  let escaped = false;
  for (let i = startIdx; i < text.length; i++) {
    const ch = text[i];
    if (escaped) {
      escaped = false;
      continue;
    }
    if (ch === '\\') {
      escaped = true;
      continue;
    }
    if (ch === '"') {
      inString = !inString;
      continue;
    }
    if (inString) continue;
    if (ch === '(') parenDepth++;
    else if (ch === ')') parenDepth = Math.max(0, parenDepth - 1);
    else if (ch === '{') braceDepth++;
    else if (ch === '}') braceDepth = Math.max(0, braceDepth - 1);
    else if (ch === ';' && parenDepth === 0 && braceDepth === 0) {
      return i;
    }
  }
  return Math.min(text.length, startIdx + 800);
}

function resolveTemplateDomainArg(
  baseName: string,
  firstTypeArgBaseName: string | undefined,
  parsedFile: ParsedFile,
  enclosingClassQName: string,
  resolver: TypeResolver
): string | null {
  const baseQ = resolver.resolveTypeName(baseName, parsedFile, enclosingClassQName);
  if (baseQ !== StackSagaConstants.SAGA_TEMPLATE) return null;
  if (!firstTypeArgBaseName) return null;
  return resolver.resolveTypeName(firstTypeArgBaseName, parsedFile, enclosingClassQName);
}

export function scanAllSagaTemplateUsages(
  resolver: TypeResolver,
  targetDomainQName?: string
): { calls: DiscoveredTemplateCall[]; unusedDeclarations: DiscoveredTemplateField[] } {
  const calls: DiscoveredTemplateCall[] = [];
  const unusedDeclarations: DiscoveredTemplateField[] = [];
  const seenCallKeys = new Set<string>();

  const recordCall = (c: DiscoveredTemplateCall, domainQName: string) => {
    const key = `${domainQName}|${c.filePath}|${c.lineNumber}|${c.usageKind}`;
    if (seenCallKeys.has(key)) return;
    seenCallKeys.add(key);
    calls.push(c);
  };

  for (const { parsedClass, parsedFile } of resolver.getAllClasses()) {
    const fieldVars: { name: string; domainQName: string; lineNumber: number }[] = [];
    for (const field of parsedClass.fields) {
      const domainQName = resolveTemplateDomainArg(
        field.type.baseName,
        field.type.typeArguments[0]?.baseName,
        parsedFile,
        parsedClass.qualifiedName,
        resolver
      );
      if (!domainQName) continue;
      if (targetDomainQName && domainQName !== targetDomainQName) continue;
      fieldVars.push({ name: field.name, domainQName, lineNumber: field.lineNumber });
    }

    const allExecutables: ParsedMethod[] = [...parsedClass.methods, ...parsedClass.constructors];

    const scanExecutableForVar = (
      exec: ParsedMethod,
      varName: string,
      domainQName: string
    ): boolean => {
      if (!exec.bodyText) return false;
      let found = false;
      const baseLine = getBodyStartLine(parsedFile.sourceText, exec.bodyStartOffset);
      const escaped = varName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
      const callRegex = new RegExp(`\\b${escaped}\\s*\\.\\s*(init|resume|getCurrentState)\\s*\\(`, 'g');

      let m: RegExpExecArray | null;
      while ((m = callRegex.exec(exec.bodyText)) !== null) {
        found = true;
        const methodName = m[1];
        const lineOffset = exec.bodyText.slice(0, m.index).split('\n').length - 1;
        const lineNumber = baseLine + lineOffset;

        if (methodName === 'init') {
          const endIdx = findStatementEnd(exec.bodyText, m.index);
          const stmt = exec.bodyText.slice(m.index, endIdx);
          const startMatch = stmt.match(
            /\.startWith\s*\(\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*\.\s*class\b/
          );
          const startExecutorRaw = startMatch ? startMatch[1] : null;
          const startExecutorQName = startExecutorRaw
            ? resolver.resolveTypeName(startExecutorRaw, parsedFile, parsedClass.qualifiedName)
            : null;
          const startLineOffset = startMatch?.index
            ? exec.bodyText.slice(0, m.index + startMatch.index).split('\n').length - 1
            : lineOffset;

          recordCall(
            {
              enclosingClass: parsedClass,
              enclosingMethodName: exec.isConstructor ? parsedClass.name : exec.name,
              usageKind: 'INIT_START',
              startExecutorRaw,
              startExecutorQName,
              filePath: parsedFile.filePath,
              lineNumber: baseLine + startLineOffset,
            },
            domainQName
          );
        } else if (methodName === 'resume') {
          recordCall(
            {
              enclosingClass: parsedClass,
              enclosingMethodName: exec.isConstructor ? parsedClass.name : exec.name,
              usageKind: 'RESUME',
              startExecutorRaw: null,
              startExecutorQName: null,
              filePath: parsedFile.filePath,
              lineNumber,
            },
            domainQName
          );
        } else if (methodName === 'getCurrentState') {
          recordCall(
            {
              enclosingClass: parsedClass,
              enclosingMethodName: exec.isConstructor ? parsedClass.name : exec.name,
              usageKind: 'GET_STATE',
              startExecutorRaw: null,
              startExecutorQName: null,
              filePath: parsedFile.filePath,
              lineNumber,
            },
            domainQName
          );
        }
      }
      return found;
    };

    // 1. Field usages across all methods/constructors
    for (const fv of fieldVars) {
      let anyCall = false;
      for (const exec of allExecutables) {
        if (scanExecutableForVar(exec, fv.name, fv.domainQName)) {
          anyCall = true;
        }
      }
      if (!anyCall) {
        unusedDeclarations.push({
          enclosingClass: parsedClass,
          domainQName: fv.domainQName,
          filePath: parsedFile.filePath,
          lineNumber: fv.lineNumber,
          hasCalls: false,
        });
      }
    }

    // 2. Method/Constructor parameter & local variable usages
    const localVarRegex =
      /\bSagaTemplate\s*<\s*([A-Za-z_][A-Za-z0-9_$.]*)\s*>\s+([A-Za-z_][A-Za-z0-9_]*)\b/g;

    for (const exec of allExecutables) {
      const scopedVars: { name: string; domainQName: string; lineNumber: number }[] = [];

      for (const param of exec.parameters) {
        const domainQName = resolveTemplateDomainArg(
          param.type.baseName,
          param.type.typeArguments[0]?.baseName,
          parsedFile,
          parsedClass.qualifiedName,
          resolver
        );
        if (!domainQName) continue;
        if (targetDomainQName && domainQName !== targetDomainQName) continue;
        scopedVars.push({ name: param.name, domainQName, lineNumber: param.lineNumber });
      }

      if (exec.bodyText) {
        const baseLine = getBodyStartLine(parsedFile.sourceText, exec.bodyStartOffset);
        localVarRegex.lastIndex = 0;
        let lm: RegExpExecArray | null;
        while ((lm = localVarRegex.exec(exec.bodyText)) !== null) {
          const domainQName = resolver.resolveTypeName(
            lm[1],
            parsedFile,
            parsedClass.qualifiedName
          );
          if (!domainQName) continue;
          if (targetDomainQName && domainQName !== targetDomainQName) continue;
          const lineOffset = exec.bodyText.slice(0, lm.index).split('\n').length - 1;
          scopedVars.push({
            name: lm[2],
            domainQName,
            lineNumber: baseLine + lineOffset,
          });
        }
      }

      for (const sv of scopedVars) {
        const anyCall = scanExecutableForVar(exec, sv.name, sv.domainQName);
        if (!anyCall) {
          unusedDeclarations.push({
            enclosingClass: parsedClass,
            domainQName: sv.domainQName,
            filePath: parsedFile.filePath,
            lineNumber: sv.lineNumber,
            hasCalls: false,
          });
        }
      }
    }
  }

  return { calls, unusedDeclarations };
}
