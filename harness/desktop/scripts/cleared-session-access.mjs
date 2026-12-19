// The pinned Harness keeps append-only session files. This compatibility policy prevents
// cleared synced sessions from being reopened through its conversation APIs. It does not
// delete files or change the person's separately authorized filesystem access.
import { readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const marker = "// nanoMuse: cleared conversation access policy v1";
const helpers = `${marker}
function nanomuseSessionParent(header) {
  return header?.origin === "subagent" ? header.parentSession : undefined;
}
function nanomuseSessionBlocked(ctx, id) {
  if (!id) return false;
  const cloud = ctx.get("nanomuseCloud");
  return !cloud || typeof cloud.isClearedSession !== "function" || cloud.isClearedSession(String(id));
}
function nanomuseSessionGuard(ctx, ...ids) {
  const id = ids.find((id) => nanomuseSessionBlocked(ctx, id));
  if (id) throw new RemoteError("session/not-found", \`session "\${id}" not found\`, { sessionId: id });
}
function nanomuseSessionCall(ctx, ids, read) {
  nanomuseSessionGuard(ctx, ...ids);
  const value = read();
  if (value && typeof value.then === "function") return value.then((result) => {
    nanomuseSessionGuard(ctx, ...ids);
    return result;
  });
  return value;
}
async function* nanomuseSessionControl(ctx, signal, read) {
  for await (const value of read(signal)) {
    if (value.type === "baseline") {
      yield { ...value, value: { ...value.value, projections: Object.fromEntries(Object.entries(value.value.projections).filter(([id]) => ctx.sessions.get(id) && !nanomuseSessionBlocked(ctx, id))) } };
    } else if (ctx.sessions.get(value.sessionId) && !nanomuseSessionBlocked(ctx, value.sessionId)) yield value;
  }
}
async function* nanomuseSessionFollow(ctx, request, signal, read) {
  const ids = request.address
    ? [request.address.sessionId, request.address.childSessionId, request.address.parentSessionId]
    : [request.sessionId];
  nanomuseSessionGuard(ctx, ...ids);
  const abort = new AbortController();
  const cloud = ctx.get("nanomuseCloud");
  const off = cloud.onChange(() => {
    if (ids.some((id) => nanomuseSessionBlocked(ctx, id))) abort.abort();
  });
  try {
    for await (const value of read(request, AbortSignal.any([signal, abort.signal]))) {
      nanomuseSessionGuard(ctx, ...ids);
      yield value;
    }
  } finally { off(); }
}
`;

function once(source, before, after, count = 1) {
  if (source.split(before).length !== count + 1) {
    throw new Error(`The Harness cleared-session seam changed: ${before.slice(0, 80)}`);
  }
  return source.split(before).join(after);
}

export function clearedSessionAccessSource(source) {
  if (source.includes(marker)) return source;
  let next = source;
  // Ordinary requests, file/media references and the upload resolver share this internal path.
  next = once(next, "\tasync resolveAgent(sessionId) {", "\tasync resolveAgent(sessionId) {\n\t\tnanomuseSessionGuard(this.ctx, sessionId);", 2);
  for (const [before, id] of [
    ["\tasync resolveObservedAgent(observation) {", "observation.header.id, nanomuseSessionParent(observation.header)"],
    ["\tasync claim(sessionId, request) {", "sessionId"],
    ["\tasync resumeObserved(sessionId, observation) {", "sessionId, nanomuseSessionParent(observation.header)"],
  ]) next = once(next, before, `${before}\n\t\tnanomuseSessionGuard(this.ctx, ${id});`);
  next = once(next, "\t\t\tconst sessionId = addressId(request.address);", "\t\t\tconst sessionId = addressId(request.address);\n\t\t\tnanomuseSessionGuard(this.ctx, sessionId, request.address.parentSessionId);");
  // Check again after asynchronous admission, immediately before adding work or a fork.
  next = once(next, "\t\t\t\t\tif (request.mode === \"steer\") agent.steer(message);", "\t\t\t\t\tnanomuseSessionGuard(this.ctx, request.sessionId);\n\t\t\t\t\tif (request.mode === \"steer\") agent.steer(message);");
  next = once(next, "\t\t\t\tawait this.ctx.agents.create({\n\t\t\t\t\tsessionId: childId,", "\t\t\t\tnanomuseSessionGuard(this.ctx, request.sessionId);\n\t\t\t\tawait this.ctx.agents.create({\n\t\t\t\t\tsessionId: childId,");
  next = once(next, "\n\t\treturn (await this.ctx.agents.resume({", "\n\t\tnanomuseSessionGuard(this.ctx, sessionId, nanomuseSessionParent(observation.header));\n\t\treturn (await this.ctx.agents.resume({");
  next = once(next, "\t\t\treturn (await this.ctx.agents.resume({", "\t\t\tnanomuseSessionGuard(this.ctx, sessionId, nanomuseSessionParent(observation.header));\n\t\t\treturn (await this.ctx.agents.resume({");
  next = once(next, "\n\t\treturn (await this.ctx.agents.create({", "\n\t\tnanomuseSessionGuard(this.ctx, sessionId);\n\t\treturn (await this.ctx.agents.create({");
  next = once(next, "\t\t\tconst agent = await resume;", "\t\t\tconst agent = await resume;\n\t\t\tif (nanomuseSessionBlocked(this.ctx, sessionId)) agent.cancel({ kind: \"user\" });\n\t\t\tnanomuseSessionGuard(this.ctx, sessionId);");
  // 迁移预检先于 commands.fork，读取磁盘前后都要检查会话是否已清除。
  const forkEntry = "\t\tasync fork(request) {";
  next = once(next, forkEntry, `${forkEntry}\n\t\t\tnanomuseSessionGuard(this.ctx, request.sessionId);`);
  const stat = 'await this.ctx.get("sessionPersistence")?.stat(request.sessionId)';
  next = once(next, `if ((${stat})?.formatStatus`, `const stored = ${stat};\n\t\t\t\tnanomuseSessionGuard(this.ctx, request.sessionId);\n\t\t\t\tif (stored?.formatStatus`);
  // The remote entry points are checked both before and after asynchronous work.
  for (const name of ["create", "selectModel", "rename", "fork", "attachment", "updateQueue"]) {
    const before = `\t\t\treturn this.commands.${name}(request);`;
    next = once(next, before, `\t\t\treturn nanomuseSessionCall(this.ctx, [request.sessionId], () => this.commands.${name}(request));`);
  }
  next = once(next, "\t\tasync prompt(request, signal) {\n\t\t\tsignal.throwIfAborted();", "\t\tasync prompt(request, signal) {\n\t\t\tnanomuseSessionGuard(this.ctx, request.sessionId);\n\t\t\tsignal.throwIfAborted();");
  next = once(next, "\t\t\treturn this.commands.prompt(request, source);", "\t\t\treturn nanomuseSessionCall(this.ctx, [request.sessionId], () => this.commands.prompt(request, source));");
  // Passive reads and subscriptions (0.2.2): one-shot calls re-check after their promise,
  // streams abort when a watched session is cleared.
  next = once(next, "\t\t\treturn this.stateController.state(request, signal);", "\t\t\treturn nanomuseSessionCall(this.ctx, [request.sessionId], () => this.stateController.state(request, signal));");
  next = once(next, "\t\t\treturn this.stateController.observeState(request, signal);", "\t\t\treturn nanomuseSessionFollow(this.ctx, request, signal, (request, signal) => this.stateController.observeState(request, signal));");
  next = once(next, "\t\t\treturn this.stateController.wait(request, signal);", "\t\t\treturn nanomuseSessionCall(this.ctx, [request.sessionId], () => this.stateController.wait(request, signal));");
  next = once(next, "\t\t\treturn this.historyController.projections(request, signal);", "\t\t\treturn nanomuseSessionCall(this.ctx, [request.sessionId], () => this.historyController.projections(request, signal));");
  next = once(next, "\t\t\treturn this.historyController.observeEvent(request, signal);", "\t\t\treturn nanomuseSessionFollow(this.ctx, request, signal, (request, signal) => this.historyController.observeEvent(request, signal));");
  next = once(next, "\t\t\treturn this.historyController.observeProjections(request, signal);", "\t\t\treturn nanomuseSessionFollow(this.ctx, request, signal, (request, signal) => this.historyController.observeProjections(request, signal));");
  next = once(next, "\t\t\treturn this.historyController.events(request, signal);", "\t\t\treturn nanomuseSessionCall(this.ctx, [request.address.sessionId, request.address.childSessionId, request.address.parentSessionId], () => this.historyController.events(request, signal));", 2);
  next = once(next, "\t\t\treturn this.webController.follow(request, signal);", "\t\t\treturn nanomuseSessionFollow(this.ctx, request, signal, (request, signal) => this.webController.follow(request, signal));");
  next = once(next, "\t\t\treturn { items: (await this.listState.list(signal)).filter((item) => this.ctx.remoteAccess.allows({", "\t\t\treturn { items: (await this.listState.list(signal)).filter((item) => !nanomuseSessionBlocked(this.ctx, item.sessionId) && !nanomuseSessionBlocked(this.ctx, item.origin === 'subagent' ? item.parentSessionId : undefined) && this.ctx.remoteAccess.allows({");
  next = once(next, "\t\t\t\titems: result.items.filter((item) => this.ctx.remoteAccess.allows({", "\t\t\t\titems: result.items.filter((item) => !nanomuseSessionBlocked(this.ctx, item.sessionId) && !nanomuseSessionBlocked(this.ctx, item.origin === 'subagent' ? item.parentSessionId : undefined) && this.ctx.remoteAccess.allows({");
  next = once(next, "\t\t\tfor await (const frame of this.controlState.control(signal)) switch (frame.type) {", "\t\t\tfor await (const frame of nanomuseSessionControl(this.ctx, signal, (signal) => this.controlState.control(signal))) switch (frame.type) {");
  next = once(next, "\t\t\treturn this.agents.resolveAgent(sessionId);", "\t\t\treturn nanomuseSessionCall(this.ctx, [sessionId], () => this.agents.resolveAgent(sessionId));");
  next = once(next, "\t\treturn this.resolve(sessionId);", "\t\treturn nanomuseSessionCall(this.ctx, [sessionId], () => this.resolve(sessionId));");
  next = once(next, "\t\treturn this.resolve(observation.header.id, observation);", "\t\treturn nanomuseSessionCall(this.ctx, [observation.header.id, nanomuseSessionParent(observation.header)], () => this.resolve(observation.header.id, observation));");
  next = once(next, "\t\t\t\t\tif (!visibleIds.has(hit.header.id)", "\t\t\t\t\tif (nanomuseSessionBlocked(this.ctx, hit.header.id) || nanomuseSessionBlocked(this.ctx, nanomuseSessionParent(hit.header))) continue;\n\t\t\t\t\tif (!visibleIds.has(hit.header.id)");
  next = once(next, "\t\t\t\titems: authorized.slice(0, 20),", "\t\t\t\titems: authorized.slice(0, 20).filter((row) => !nanomuseSessionBlocked(this.ctx, row.sessionId) && !nanomuseSessionBlocked(this.ctx, nanomuseSessionParent(visible.find((record) => record.header.id === row.sessionId)?.header))),");
  next = once(next, 'ctx.emit("api-session/added", this.listState.summaryFor(session));', 'if (!nanomuseSessionBlocked(ctx, session.id) && !nanomuseSessionBlocked(ctx, nanomuseSessionParent(session.header))) ctx.emit("api-session/added", this.listState.summaryFor(session));');
  next = once(next, 'if (ctx.sessions.get(agent.id) === agent.session) ctx.emit("api-session/added",', 'if (!nanomuseSessionBlocked(ctx, agent.id) && !nanomuseSessionBlocked(ctx, nanomuseSessionParent(agent.session.header)) && ctx.sessions.get(agent.id) === agent.session) ctx.emit("api-session/added",');
  for (const [before, id] of [
    ['\t\t\tctx.on("agent/status", ({ agent, status }) => {', 'agent.id, nanomuseSessionParent(agent.session.header)'],
    ['\t\t\tctx.on("agent/error", ({ agent, error }) => {', 'agent.id, nanomuseSessionParent(agent.session.header)'],
    ['\t\t\tctx.on("session/event", (session, event) => {', 'session.id, nanomuseSessionParent(session.header)'],
  ]) next = once(next, before, before + `\n\t\t\t\tif ([${id}].some((id) => nanomuseSessionBlocked(ctx, id))) return;`);
  next = once(next, "\t\tconst attached = this.ctx.sessions.get(sessionId);\n\t\tif (attached !== void 0 && hasApiSessionSubagentOwner(attached)) return { error: apiSessionSubagentOwnershipError(sessionId) };", "\t\tconst attached = this.ctx.sessions.get(sessionId);\n\t\tnanomuseSessionGuard(this.ctx, nanomuseSessionParent(attached?.header));\n\t\tif (attached !== void 0 && hasApiSessionSubagentOwner(attached)) return { error: apiSessionSubagentOwnershipError(sessionId) };");
  // Cold list/search must not use cleared logs even when the final visible page is full.
  next = once(next, "\t\tfor (const record of records) {", "\t\tfor (const record of records) {\n\t\t\tif (nanomuseSessionBlocked(this.ctx, record.header.id) || nanomuseSessionBlocked(this.ctx, nanomuseSessionParent(record.header))) continue;");
  next = once(next, "visible.filter((record) => record.header.cwd !== void 0)", "visible.filter((record) => record.header.cwd !== void 0 && !nanomuseSessionBlocked(this.ctx, record.header.id) && !nanomuseSessionBlocked(this.ctx, nanomuseSessionParent(record.header)))");
  next = once(next, "\t\tfor (const session of sessions) {", "\t\tfor (const session of sessions) {\n\t\t\tif (nanomuseSessionBlocked(this.ctx, session.id) || nanomuseSessionBlocked(this.ctx, nanomuseSessionParent(session.header))) continue;");
  return helpers + next;
}

export function clearedFileUploadSource(source) {
  if (source.includes(marker)) return source;
  let next = once(source, "\t\tassertOrdinaryAgent(agent) {", "\t\tassertOrdinaryAgent(agent) {\n\t\t\tnanomuseSessionGuard(this.ctx, agent.id, nanomuseSessionParent(agent.session.header));");
  next = once(next, "\t\tasync resolveAgent(sessionId) {", "\t\tasync resolveAgent(sessionId) {\n\t\t\tnanomuseSessionGuard(this.ctx, sessionId);");
  next = once(next, "\t\t\tif (this.ctx.agents.get(agent.id) !== agent)", "\t\t\tnanomuseSessionGuard(this.ctx, agent.id, nanomuseSessionParent(agent.session.header));\n\t\t\tif (this.ctx.agents.get(agent.id) !== agent)");
  return helpers + next;
}

export function patchClearedSessionAccess(stage) {
  for (const [name, transform] of [["dsh-api-session-controller", clearedSessionAccessSource], ["dsh-client-file-upload", clearedFileUploadSource]]) {
    const root = join(stage, "node_modules", "@deepseek-ai", name);
    const manifest = JSON.parse(readFileSync(join(root, "package.json"), "utf8"));
    if (manifest.version !== "0.2.2-rc.5") throw new Error(`Review cleared-session access for ${name} ${manifest.version}.`);
    const path = join(root, "lib", "index.js");
    const source = readFileSync(path, "utf8");
    const next = transform(source);
    if (source !== next) writeFileSync(path, next);
  }
}
