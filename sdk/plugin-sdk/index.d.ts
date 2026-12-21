/**
 * @purrcat/plugin-sdk — Canonical TypeScript API Definitions
 * Kept in 1:1 parity with runtime/plugin-kernel.mjs & runtime/plugin-worker-host.mjs.
 */

export type ExecutionTier = "process-isolated" | "worker-isolated" | "trusted-in-process";

export type PluginKind = "local" | "community" | "builtin" | "core";

export type PluginCapability =
  | "host.info"
  | "log"
  | "lifecycle"
  | "storage.local"
  | "secrets.local"
  | "net.http"
  | "llm.invoke"
  | "settings.schema"
  | "commands"
  | "rpc"
  | "events.observe"
  | "events.publish"
  | "bridge.provide"
  | "bridge.call"
  | "bot.observe"
  | "bot.driver"
  | "ui.panel"
  | "ui.composerAction"
  | "ui.sdui"
  | "ui.slot"
  | "hooks.prompt"
  | "services.provide"
  | "services.consume"
  | "workspace.read"
  | "workspace.write"
  | "agent.driver"
  | "provider.translator"
  | "deps.npm";

export type UiSlotName =
  | "nav.tab"
  | "global.overlay"
  | "home.topbar"
  | "home.banner"
  | "home.footer"
  | "home.replace"
  | "chat.topbar"
  | "chat.banner"
  | "chat.composerBar"
  | "chat.messageFooter"
  | "chat.replace"
  | "files.toolbar"
  | "files.banner"
  | "files.replace"
  | "ssh.toolbar"
  | "ssh.banner"
  | "ssh.replace"
  | "terminal.toolbar"
  | "settings.section"
  | "settings.replace"
  | "studio.toolbar";

export type SduiNodeType =
  | "column" | "row" | "flow" | "card" | "section" | "divider" | "spacer"
  | "text" | "badge" | "metric" | "progress" | "kv" | "code" | "list"
  | "button" | "toggle" | "input" | "container" | "field" | "form_item"
  | "actions" | "tag" | "action" | "switch" | "textarea"
  | "checkbox" | "number" | "number_field" | "avatar" | "task" | "tool"
  | "sources" | "citations" | "chart" | "table" | "tabs" | "accordion"
  | "collapsible" | "stepper" | "timeline" | "swimlane" | "graph" | "dag"
  | "slider" | "select" | "segmented" | "chips" | "radio" | "combobox"
  | "multi_select" | "checklist" | "tree" | "diff" | "callout" | "alert"
  | "meter" | "context_meter" | "banner" | "kbd" | "empty" | "skeleton"
  | "breadcrumb" | "agent_branches" | "checkpoints" | "trace" | "waterfall"
  | "flowchart" | "grid" | "markdown" | "image" | "compare" | "before_after";

export type SduiActionType =
  | "rpc"
  | "command"
  | "panel"
  | "surface"
  | "navigate"
  | "prompt"
  | "copy"
  | "refresh"
  | "set"
  | "reset"
  | "notify"
  | "submit";

export interface SduiAction {
  type: SduiActionType;
  method?: string;
  params?: Record<string, unknown>;
  command?: string;
  args?: string;
  panelId?: string;
  surfaceId?: string;
  route?: string;
  fullScreen?: boolean;
  text?: string;
  prefix?: string;
  key?: string;
  value?: unknown;
  message?: string;
  [extra: string]: unknown;
}

export interface SduiNode {
  type: SduiNodeType;
  id?: string;
  text?: string;
  title?: string;
  subtitle?: string;
  label?: string;
  value?: unknown;
  tone?: "default" | "accent" | "success" | "warning" | "danger" | "muted";
  action?: SduiAction;
  children?: SduiNode[];
  items?: unknown[];
  [prop: string]: unknown;
}

export interface SduiTree {
  title?: string;
  subtitle?: string;
  hidden?: boolean;
  refreshIntervalMs?: number;
  nodes: SduiNode[];
}

export interface PluginManifest {
  manifestVersion?: string;
  apiVersion?: string;
  id: string;
  name: string;
  version: string;
  description?: string;
  author?: string;
  kind?: PluginKind;
  executionTier?: ExecutionTier;
  entrypoint?: string;
  capabilities?: {
    required?: PluginCapability[];
    optional?: PluginCapability[];
  };
  allowedDomains?: string[];
  workspaceScopes?: string[];
  dependencies?: Record<string, string>;
  bridgeTargets?: Array<{ pluginId: string; endpoints?: string[] }>;
  bridgeClients?: Array<{ pluginId: string; endpoints?: string[] }>;
  flows?: Array<Record<string, unknown>>;
  settingsSchema?: Record<string, unknown>;
}

export interface PluginNetFetchOptions {
  method?: "GET" | "POST" | "PUT" | "PATCH" | "DELETE" | "HEAD";
  headers?: Record<string, string>;
  body?: string;
  timeoutMs?: number;
  maxBytes?: number;
  maxRedirects?: number;
}

export interface PluginNetFetchResponse {
  ok: boolean;
  status: number;
  url: string;
  headers: Record<string, string>;
  body: string;
}

export interface PluginLlmMessage {
  role: "system" | "user" | "assistant";
  content: string;
}

export interface PluginLlmRequest {
  providerId?: string;
  model?: string;
  system?: string;
  prompt?: string;
  messages?: PluginLlmMessage[];
  temperature?: number;
  maxTokens?: number;
  timeoutMs?: number;
}

export interface PluginLlmResponse {
  ok: boolean;
  text: string;
  model?: string;
  usage?: {
    inputTokens?: number;
    outputTokens?: number;
    cacheReadTokens?: number;
    cacheCreationTokens?: number;
  };
}

export interface PluginUiSlotDefinition {
  id: string;
  slot: UiSlotName;
  label: string;
  description?: string;
  badge?: string;
  icon?: string;
  priority?: number;
  surfaceId?: string;
  panelId?: string;
  command?: string;
  alignment?: "topStart" | "topCenter" | "topEnd" | "centerStart" | "center" | "centerEnd" | "bottomStart" | "bottomCenter" | "bottomEnd";
  render?: (input: { cwd?: string; params?: Record<string, unknown> }) => SduiTree | Promise<SduiTree>;
}

export interface PluginTranslatorDefinition {
  id: string;
  name?: string;
  description?: string;
  baseProtocol?: string;
  toUpstream: (
    request: {
      path?: string;
      url?: string;
      headers?: Record<string, string>;
      body?: Record<string, unknown>;
    },
    context?: Record<string, unknown>
  ) =>
    | {
        path?: string;
        url?: string;
        headers?: Record<string, string>;
        body?: Record<string, unknown>;
      }
    | Promise<{
        path?: string;
        url?: string;
        headers?: Record<string, string>;
        body?: Record<string, unknown>;
      }>;
  fromUpstream?: (response: unknown, context?: Record<string, unknown>) => unknown | Promise<unknown>;
  fromUpstreamChunk?: (
    chunk: unknown,
    context?: Record<string, unknown>
  ) =>
    | null
    | undefined
    | string
    | {
        text?: string;
        thinking?: string;
        reasoning?: string;
        finish_reason?: string;
        usage?: Record<string, number>;
        tool_calls?: Array<Record<string, unknown>>;
      }
    | Promise<unknown>;
}

export interface PluginAgentDriverDefinition {
  id: string;
  name: string;
  description?: string;
  protocol?: string;
  listModels?: () => Array<string | { id: string; label?: string }> | Promise<Array<string | { id: string; label?: string }>>;
  execute: (input: {
    prompt: string;
    cwd?: string;
    sessionId?: string;
    model?: string;
    history?: Array<{ role: string; content: string }>;
    emitChunk?: (text: string) => void;
    emitThought?: (text: string) => void;
    emitTool?: (tool: Record<string, unknown>) => void;
    emitPlan?: (plan: Record<string, unknown>) => void;
    signal?: AbortSignal;
  }) => string | { text?: string } | Promise<string | { text?: string }>;
}

export interface PluginContext {
  readonly pluginId: string;
  readonly host: {
    readonly hostId: string;
    readonly apiVersion: string;
    readonly manifestVersion: string;
    readonly executionTier: ExecutionTier;
    readonly capabilities: readonly PluginCapability[];
  };
  readonly log: {
    info(message: string): void;
    warn(message: string): void;
    error(message: string): void;
  };
  onDispose(cleanup: () => void | Promise<void>): () => void;
  readonly settings: {
    get(): Record<string, unknown>;
    onChange(listener: (next: Record<string, unknown>) => void): () => void;
  };
  readonly storage?: {
    get(key: string): Promise<unknown>;
    set(key: string, value: unknown): Promise<void>;
    delete(key: string): Promise<void>;
    list(): Promise<string[]>;
  };
  readonly secrets?: {
    get(key: string): Promise<string | null>;
    has(key: string): Promise<boolean>;
    set(key: string, value: string): Promise<void>;
    delete(key: string): Promise<void>;
    listKeys(): Promise<string[]>;
  };
  readonly net?: {
    fetch(url: string, options?: PluginNetFetchOptions): Promise<PluginNetFetchResponse>;
  };
  readonly llm?: {
    complete(request: PluginLlmRequest): Promise<PluginLlmResponse>;
  };
  readonly workspace?: {
    readText?(filePath: string, maxBytes?: number): Promise<string>;
    writeText?(filePath: string, text: string): Promise<{ ok: boolean; path: string; bytes: number }>;
    readDir?(targetDir?: string): Promise<Array<{ name: string; type: string; size?: number }>>;
  };
  readonly commands?: {
    register(
      name: string,
      spec: {
        description?: string;
        promptTemplate?: string;
        handler?: (input: { args: string; cwd?: string; sessionId?: string }) => unknown | Promise<unknown>;
      }
    ): void;
  };
  readonly panels?: {
    register(panel: {
      id: string;
      title: string;
      description?: string;
      htmlFile?: string;
      render?: (input: { cwd?: string }) => { html?: string; title?: string; kind?: string } | Promise<{ html?: string; title?: string; kind?: string }>;
    }): void;
  };
  readonly composer?: {
    registerAction(action: {
      id: string;
      label: string;
      icon?: string;
      description?: string;
      command?: string;
      panelId?: string;
      surfaceId?: string;
    }): void;
  };
  readonly rpc?: {
    register(method: string, handler: (params: Record<string, unknown>) => unknown | Promise<unknown>): void;
  };
  readonly ui?: {
    registerSurface?(surface: {
      id: string;
      title: string;
      description?: string;
      render: (input: { cwd?: string; params?: Record<string, unknown> }) => SduiTree | Promise<SduiTree>;
    }): void;
    registerSlot?(slot: PluginUiSlotDefinition): void;
    invalidateSurface?(surfaceId?: string): Promise<void> | void;
  };
  readonly hooks?: {
    onBeforePrompt(handler: (input: { text: string; agentId?: string; sessionId?: string; cwd?: string }) => unknown | Promise<unknown>): () => void;
    onAfterResponse(handler: (input: { text: string; agentId?: string; sessionId?: string; cwd?: string }) => unknown | Promise<unknown>): () => void;
  };
  readonly events?: {
    observe?(topic: string, handler: (payload: Record<string, unknown>) => void | Promise<void>): () => void;
    publish?(topic: string, data?: Record<string, unknown>): Promise<void> | void;
  };
  readonly bridge?: {
    provide?(name: string, handler: (data: unknown, meta: { callerId: string }) => unknown | Promise<unknown>): void;
    call?(pluginId: string, name: string, data?: unknown): Promise<unknown>;
  };
  readonly drivers?: {
    register(driver: PluginAgentDriverDefinition): void;
    list(): Array<{ id: string; name: string; protocol: string; builtin: boolean; executable: boolean; description?: string; pluginId?: string }>;
  };
  readonly providers?: {
    registerTranslator(translator: PluginTranslatorDefinition): void;
  };
}

export interface PluginModule {
  activate(ctx: PluginContext): void | Promise<void>;
  deactivate?(): void | Promise<void>;
}
