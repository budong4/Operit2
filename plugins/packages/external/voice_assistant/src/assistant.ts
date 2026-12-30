import type { Chat } from "../../../../types/v201/chat";

export const WINDOW = "assistant";
export const ACCESS = "overlay-permission";
export const ROUTE = "toolpkg:com.operit.voice_assistant:ui:assistant";

type Phase = "idle" | "listening" | "recognizing" | "thinking" | "speaking" | "done" |
  "capturing" | "review" | "preparing" | "silent" | "noChat" | "noReply" | "stopping" | "error";

type Layout = "full" | "half" | "bubble";

type Screenshot = { path: string; size: number };

export type StepItem = {
  id: string;
  tool: string;
  label: string;
  detail: string;
  status: "running" | "done" | "error";
};

type RawPart = {
  partId?: string;
  kind?: string;
  content?: string;
  toolCallId?: string | null;
  toolName?: string | null;
  attributes?: Record<string, string>;
  arguments?: unknown;
  incomplete?: boolean;
};

const SILENT_TOOLS = new Set([
  "use_package",
  "list_windows",
  "focus_window",
  "get_page_info",
  "get_page_screenshot_image",
  "complete_ui_operation",
  "sleep",
]);

const TOOL_LABELS_ZH: Record<string, string> = {
  list_media_apps: "查找音乐应用",
  play_media: "后台播放音乐",
  media_control: "控制媒体播放",
  open_uri: "直达目标页面",
  set_alarm: "设置闹钟",
  set_timer: "设置倒计时",
  list_installed_apps: "查找已安装应用",
  app_launch: "启动应用",
  start_app: "启动应用",
  stop_app: "停止应用",
  operate_ui: "自动操作应用",
  get_notifications: "读取通知",
  get_device_location: "获取当前位置",
  get_device_info: "读取设备信息",
  get_system_setting: "读取系统设置",
  modify_system_setting: "修改系统设置",
  query_memory: "查找记忆偏好",
  create_memory: "记住偏好",
  update_memory: "更新记忆",
  update_user_preferences: "更新偏好设置",
  visit_web: "访问网页",
  http_request: "请求网络数据",
  terminal: "执行终端命令",
};

const TOOL_LABELS_EN: Record<string, string> = {
  list_media_apps: "Finding music apps",
  play_media: "Playing music",
  media_control: "Controlling media",
  open_uri: "Opening link",
  set_alarm: "Setting alarm",
  set_timer: "Setting timer",
  list_installed_apps: "Listing apps",
  app_launch: "Launching app",
  start_app: "Launching app",
  stop_app: "Stopping app",
  operate_ui: "Operating app",
  get_notifications: "Reading notifications",
  get_device_location: "Checking location",
  get_device_info: "Reading device info",
  get_system_setting: "Reading setting",
  modify_system_setting: "Updating setting",
  query_memory: "Checking memory",
  create_memory: "Saving preference",
  update_memory: "Updating memory",
  update_user_preferences: "Updating preferences",
  visit_web: "Opening web page",
  http_request: "Fetching data",
  terminal: "Running command",
};

/** Cleans markdown syntax and reasoning tags so TTS reads natural spoken prose. */
export function toSpokenText(raw: string): string {
  return raw
    .replace(/<think>[\s\S]*?<\/think>/gi, "")
    .replace(/```[\s\S]*?```/g, " ")
    .replace(/`([^`]+)`/g, "$1")
    .replace(/!\[[^\]]*\]\([^)]*\)/g, "")
    .replace(/\[([^\]]+)\]\([^)]*\)/g, "$1")
    .replace(/^\s{0,3}#{1,6}\s+/gm, "")
    .replace(/^\s*[-*+]\s+/gm, "")
    .replace(/(\*\*|__|\*|~~)/g, "")
    .replace(/\s+/g, " ")
    .trim();
}

function isChineseLocale(): boolean {
  if (typeof getLang !== "function") return true;
  return getLang().toLowerCase().startsWith("zh");
}

function extractArgRecord(args: unknown): Record<string, unknown> {
  if (!args || typeof args !== "object") return {};
  const obj = args as Record<string, unknown>;
  const source = obj.values && typeof obj.values === "object" ? (obj.values as Record<string, unknown>) : obj;
  const out: Record<string, unknown> = {};
  for (const [key, value] of Object.entries(source)) {
    if (value && typeof value === "object") {
      const tagged = value as Record<string, unknown>;
      if (typeof tagged.text === "string") {
        out[key] = tagged.text;
        continue;
      }
      if ("value" in tagged) {
        out[key] = tagged.value;
        continue;
      }
    }
    out[key] = value;
  }
  return out;
}

function unwrapToolCall(part: RawPart): { tool: string; params: Record<string, unknown> } {
  const rawName = (part.toolName ?? part.attributes?.name ?? "").trim();
  const args = extractArgRecord(part.arguments);
  if (rawName === "package_proxy" && typeof args.tool_name === "string" && args.tool_name.trim()) {
    const innerName = args.tool_name.trim();
    const shortName = innerName.includes(":") ? innerName.slice(innerName.lastIndexOf(":") + 1) : innerName;
    let params: Record<string, unknown> = {};
    if (typeof args.params === "string") {
      try {
        const parsed = JSON.parse(args.params);
        if (parsed && typeof parsed === "object") params = parsed as Record<string, unknown>;
      } catch {
        // Ignore partial JSON while streaming.
      }
    } else if (args.params && typeof args.params === "object") {
      params = args.params as Record<string, unknown>;
    }
    return { tool: shortName, params };
  }
  const shortName = rawName.includes(":") ? rawName.slice(rawName.lastIndexOf(":") + 1) : rawName;
  return { tool: shortName, params: args };
}

function formatToolStep(tool: string, params: Record<string, unknown>): { label: string; detail: string } {
  const zh = isChineseLocale();
  const table = zh ? TOOL_LABELS_ZH : TOOL_LABELS_EN;
  const label = table[tool] ?? (tool || (zh ? "执行操作" : "Running tool"));
  const candidate =
    typeof params.query === "string" && params.query.trim() ? params.query.trim()
    : typeof params.task === "string" && params.task.trim() ? params.task.trim()
    : typeof params.command === "string" && params.command.trim() ? params.command.trim()
    : typeof params.package_name === "string" && params.package_name.trim() ? params.package_name.trim()
    : typeof params.uri === "string" && params.uri.trim() ? params.uri.trim()
    : typeof params.title === "string" && params.title.trim() ? params.title.trim()
    : typeof params.message === "string" && params.message.trim() ? params.message.trim()
    : "";
  const detail = candidate.length > 26 ? `${candidate.slice(0, 25)}…` : candidate;
  return { label, detail };
}

function extractSteps(parts: RawPart[]): StepItem[] {
  const resultsById = new Map<string, RawPart>();
  const resultsByNameCount = new Map<string, RawPart[]>();
  for (const part of parts) {
    if (part.kind !== "tool_result") continue;
    if (part.toolCallId) resultsById.set(part.toolCallId, part);
    const name = (part.toolName ?? "").trim();
    if (name) {
      const list = resultsByNameCount.get(name) ?? [];
      list.push(part);
      resultsByNameCount.set(name, list);
    }
  }
  const consumedByName = new Map<string, number>();
  const steps: StepItem[] = [];
  for (let i = 0; i < parts.length; i++) {
    const part = parts[i];
    if (part.kind !== "tool_call") continue;
    const { tool, params } = unwrapToolCall(part);
    if (!tool || tool === "use_package") continue;
    let result: RawPart | undefined;
    if (part.toolCallId && resultsById.has(part.toolCallId)) {
      result = resultsById.get(part.toolCallId);
    } else if (part.toolName) {
      const list = resultsByNameCount.get(part.toolName.trim());
      const cursor = consumedByName.get(part.toolName.trim()) ?? 0;
      if (list && cursor < list.length) {
        result = list[cursor];
        consumedByName.set(part.toolName.trim(), cursor + 1);
      }
    }
    const status: StepItem["status"] = !result
      ? "running"
      : result.attributes?.status === "error"
        ? "error"
        : "done";
    const { label, detail } = formatToolStep(tool, params);
    steps.push({
      id: part.toolCallId || part.partId || `${tool}-${i}`,
      tool,
      label,
      detail,
      status,
    });
  }
  return steps;
}

/** Keeps recordings and the unapproved screenshot private to a single overlay. */
export class Assistant {
  private phase: Phase = "idle";
  private question = "";
  private answer = "";
  private error = "";
  private steps: StepItem[] = [];
  private activeStatus = "";
  private muted = false;
  private layout: Layout = "full";
  private resizing = false;
  private shot: Screenshot | null = null;
  private chatId = "";
  private playbackId = "";
  private activeStream: AsyncIterator<unknown> | null = null;
  private speechChain: Promise<void> = Promise.resolve();
  private speechSeq = 0;
  private lastCueAt = 0;
  private generation = 0;
  private closed = false;

  /** Connects one visible screen to its own turn state. */
  constructor(private readonly publish: (state: ReturnType<Assistant["snapshot"]>) => void) {}

  /** Supplies the DSL image node and progress timeline with current turn state. */
  snapshot() {
    return {
      phase: this.phase,
      question: this.question,
      answer: this.answer,
      steps: this.steps,
      activeStatus: this.activeStatus,
      muted: this.muted,
      error: this.error,
      layout: this.layout,
      preview: this.shot ? this.shot.path : null,
    };
  }

  /** Pushes phase changes without remounting the animated surface. */
  private display(phase: Phase): void {
    this.phase = phase;
    if (!this.closed) this.publish(this.snapshot());
  }

  /** Preserves a readable reply when speech synthesis itself fails. */
  private failed(reason: unknown): void {
    this.error = reason instanceof Error ? reason.message : String(reason);
    this.activeStatus = "";
    this.display("error");
  }

  /** Changes only the native bounds, keeping the microphone and current turn alive. */
  async resize(layout: Layout): Promise<void> {
    if (this.closed || this.resizing || this.phase === "capturing" || this.layout === layout) return;
    this.resizing = true;
    const previous = this.layout;
    const windows = ToolPkg.ui.floatingWindows;
    try {
      if (layout === "bubble") {
        // Replace the large controls before shrinking their native surface.
        this.layout = layout;
        this.display(this.phase);
        await windows.setBubble(WINDOW);
      } else if (layout === "half") await windows.setBottomHalf(WINDOW);
      else await windows.setFullscreen(WINDOW, true);
      this.layout = layout;
    } catch (error) {
      this.layout = previous;
      this.error = String(error);
    } finally {
      this.resizing = false;
      this.display(this.phase);
    }
  }

  /** Captures only on request, with the overlay removed from the compositor. */
  async capture(): Promise<void> {
    if (this.closed || this.shot || this.resizing ||
        !["idle", "done", "silent", "noChat", "noReply", "error"].includes(this.phase)) return;
    const windows = ToolPkg.ui.floatingWindows;
    this.error = "";
    this.display("capturing");
    let path = "";
    try {
      await windows.hide(WINDOW);
      try {
        if (!this.closed) path = await toolCall("capture_screenshot", {});
      } finally {
        if (!this.closed) await windows.show(WINDOW);
      }
      if (this.closed) return;
      const info = await Tools.Files.info(path);
      if (!info.exists || info.size <= 0) throw new Error("Screenshot unavailable");
      if (this.closed) return;
      this.shot = { path, size: info.size };
      path = "";
      this.question = this.answer = this.activeStatus = "";
      this.steps = [];
      this.display("idle");
    } catch (error) { this.failed(error); }
    finally { if (path) await Tools.Files.deleteFile(path); }
  }

  /** Revokes preview access immediately and deletes the unsubmitted image. */
  async removeScreen(): Promise<void> {
    const shot = this.shot;
    if (!shot) return;
    this.shot = null;
    this.display(this.phase);
    const removed = await Tools.Files.deleteFile(shot.path);
    if (!removed.successful) throw new Error(removed.details);
  }

  /** Records a single utterance and waits for explicit approval of any screenshot. */
  private async listen(): Promise<void> {
    const generation = ++this.generation;
    this.error = this.question = this.answer = this.activeStatus = "";
    this.steps = [];
    this.display("listening");
    try {
      const audio = await ToolPkg.ui.floatingWindows.record(WINDOW, { maxDurationMs: 20000, silenceMs: 950 });
      if (generation !== this.generation) return;
      if (!audio) return this.display("silent");
      this.display("recognizing");
      const { text } = await Tools.Stt.transcribe(audio);
      if (generation !== this.generation) return;
      this.question = text.trim();
      if (!this.question) return this.display("silent");
      if (this.shot) return this.display("review");
      await this.submit(generation);
    } catch (error) {
      if (generation === this.generation) this.failed(error);
    }
  }

  /** Retains a confirmed image in the chat's VFS storage once, just before dispatch. */
  private async attachment(shot: Screenshot): Promise<Chat.SendAttachment> {
    const directory = `${ToolPkg.getSpaceDataDir()}/screens`;
    const created = await Tools.Files.mkdir(directory, true);
    if (!created.successful) throw new Error(created.details);
    const fileName = shot.path.slice(shot.path.lastIndexOf("/") + 1);
    const path = `${directory}/${fileName}`;
    const copied = await Tools.Files.copy(shot.path, path);
    if (!copied.successful) throw new Error(copied.details);
    return { vfsPath: path, filePath: path, fileName, mimeType: "image/png", fileSize: shot.size, content: "" };
  }

  /** Serializes incremental speech segments for one turn so cues and replies never collide. */
  private queueSpeech(rawText: string, generation: number, playbackIdOverride?: string, isFinal = false): Promise<void> {
    const spoken = toSpokenText(rawText);
    if (!spoken || this.muted || generation !== this.generation || this.closed) {
      return Promise.resolve();
    }
    const task = this.speechChain.then(async () => {
      if (this.muted || generation !== this.generation || this.closed) return;
      const id = playbackIdOverride ?? `assistant-${this.chatId}-step-${++this.speechSeq}`;
      this.playbackId = id;
      if (isFinal) this.display("speaking");
      try {
        await Tools.Tts.speak({ text: spoken, playbackId: id, interrupt: false, waitForCompletion: true });
      } catch (error) {
        if (isFinal) throw error;
      }
    });
    this.speechChain = task.catch(() => {});
    return task;
  }

  /** Sends a confirmed turn, streams live tool/text progress, and narrates steps and final reply. */
  private async submit(generation: number): Promise<void> {
    this.display("preparing");
    let pending: Chat.SendAttachment | null = null;
    this.steps = [];
    this.activeStatus = "";
    this.speechChain = Promise.resolve();
    this.lastCueAt = 0;
    try {
      const { currentChatId } = await Tools.Chat.listChats({ limit: 1 });
      if (generation !== this.generation) return;
      if (!currentChatId) return this.display("noChat");
      if (this.shot) {
        pending = await this.attachment(this.shot);
        await this.removeScreen();
        if (generation !== this.generation) return;
      }
      this.chatId = currentChatId;
      this.display("thinking");
      const request: Chat.SendRequest = {
        kind: "submit",
        chatId: this.chatId,
        runtime: "main",
        turn: { kind: "execute" },
        notifyReply: false,
        input: { text: this.question, attachments: pending ? [pending] : [], replyToMessageTimestamp: null },
      };
      pending = null;

      let turn: { outcome: { type: string; message?: string }; aiResponse?: string | null; sentAt?: number } | null = null;
      const spokenPartIds = new Set<string>();
      const spokenStepIds = new Set<string>();
      let lastParts: RawPart[] = [];

      if (typeof Tools.Chat.sendMessageStreaming === "function") {
        const iterable = Tools.Chat.sendMessageStreaming(request);
        const iterator = iterable[Symbol.asyncIterator]();
        this.activeStream = iterator;
        try {
          while (true) {
            const next = await iterator.next();
            if (next.done) break;
            if (generation !== this.generation) return;
            const event = next.value as { type?: string; parts?: RawPart[]; result?: typeof turn };
            if (event.type === "part" && Array.isArray(event.parts)) {
              lastParts = event.parts;
              const steps = extractSteps(event.parts);
              this.steps = steps;
              const running = [...steps].reverse().find(step => step.status === "running");
              this.activeStatus = running
                ? (running.detail ? `${running.label}：${running.detail}` : `${running.label}…`)
                : "";
              const proseBlocks = event.parts
                .filter(part => part.kind === "markdown" && typeof part.content === "string" && part.content.trim())
                .map(part => part.content!.trim());
              if (proseBlocks.length > 0) {
                this.answer = proseBlocks.join("\n\n");
              }
              this.display("thinking");

              // Speak completed intermediate assistant narration that precedes a tool call.
              if (!this.muted) {
                let spokeProse = false;
                const lastToolIndex = event.parts.reduce((idx, p, i) => (p.kind === "tool_call" ? i : idx), -1);
                for (let i = 0; i < lastToolIndex; i++) {
                  const part = event.parts[i];
                  if (part.kind !== "markdown" || part.incomplete) continue;
                  const pid = part.partId || `md-${i}`;
                  if (spokenPartIds.has(pid)) continue;
                  const text = part.content?.trim() ?? "";
                  if (!text) continue;
                  spokenPartIds.add(pid);
                  spokeProse = true;
                  this.lastCueAt = Date.now();
                  void this.queueSpeech(text, generation);
                }
                if (!spokeProse && running && !SILENT_TOOLS.has(running.tool) && !spokenStepIds.has(running.id)) {
                  const now = Date.now();
                  if (now - this.lastCueAt >= 2500) {
                    spokenStepIds.add(running.id);
                    this.lastCueAt = now;
                    const cue = isChineseLocale() ? `正在${running.label}` : running.label;
                    void this.queueSpeech(cue, generation);
                  }
                }
              }
            } else if (event.type === "completed" && event.result) {
              turn = event.result;
            }
          }
        } finally {
          if (this.activeStream === iterator) this.activeStream = null;
        }
      } else {
        turn = await Tools.Chat.sendMessage(request);
      }

      if (generation !== this.generation) return;
      if (!turn) return this.display("noReply");
      if (turn.outcome.type === "blocked" && turn.outcome.message) throw new Error(turn.outcome.message);
      this.activeStatus = "";

      const finalAnswer = turn.aiResponse?.trim() || this.answer.trim();
      if (!finalAnswer) return this.display("noReply");
      this.answer = finalAnswer;

      // Determine which final prose still needs to be spoken so we never repeat earlier step narration.
      let remainingSpeech = finalAnswer;
      if (spokenPartIds.size > 0 && lastParts.length > 0) {
        const unspoken = lastParts
          .map((part, i) => ({ part, pid: part.partId || `md-${i}` }))
          .filter(({ part, pid }) => part.kind === "markdown" && !spokenPartIds.has(pid) && part.content?.trim())
          .map(({ part }) => part.content!.trim());
        remainingSpeech = unspoken.join("\n\n").trim();
      }

      if (!this.muted) {
        const finalPlaybackId = `assistant-${currentChatId}-${turn.sentAt ?? Date.now()}`;
        if (remainingSpeech) {
          await this.queueSpeech(remainingSpeech, generation, finalPlaybackId, true);
        } else {
          this.display("speaking");
          await this.speechChain;
        }
      }
      if (generation === this.generation) this.display("done");
    } catch (error) {
      if (generation === this.generation) this.failed(error);
    } finally {
      if (pending) await Tools.Files.deleteFile(pending.filePath);
    }
  }

  /** Invalidates pending STT and releases only the operation owned by this turn. */
  private async stop(): Promise<void> {
    ++this.generation;
    const phase = this.phase;
    const stream = this.activeStream;
    this.activeStream = null;
    this.activeStatus = "";
    this.display("stopping");
    if (stream && typeof stream.return === "function") {
      try { await stream.return(); } catch {}
    }
    if (phase === "listening") await ToolPkg.ui.floatingWindows.cancelRecording(WINDOW);
    if (phase === "thinking") {
      await Tools.Chat.cancel(this.chatId);
      if (this.playbackId && typeof Tools.Tts?.cancel === "function") {
        try { await Tools.Tts.cancel(this.playbackId); } catch {}
      }
    }
    if (phase === "speaking") await Tools.Tts.cancel(this.playbackId);
  }

  /** Keeps the event channel free for finish, cancel and interrupt while a turn runs. */
  async primary(): Promise<void> {
    if (this.closed || ["stopping", "capturing", "preparing"].includes(this.phase)) return;
    try {
      if (this.phase === "review") {
        void this.submit(this.generation);
        return;
      }
      if (this.phase === "listening") {
        await ToolPkg.ui.floatingWindows.finishRecording(WINDOW);
        return;
      }
      if (this.phase === "thinking" || this.phase === "recognizing") {
        await this.stop();
        return this.display("idle");
      }
      if (this.phase === "speaking") await this.stop();
      if (!this.closed) void this.listen();
    } catch (error) { this.failed(error); }
  }

  /** Silences the current playback immediately and remembers the choice for this window. */
  async toggleAudio(): Promise<void> {
    if (this.closed || this.phase === "stopping") return;
    this.muted = !this.muted;
    if (this.phase === "speaking") {
      try {
        await this.stop();
        this.display("done");
      } catch (error) { this.failed(error); }
    } else {
      if (this.muted && this.playbackId && typeof Tools.Tts?.cancel === "function") {
        try { await Tools.Tts.cancel(this.playbackId); } catch {}
      }
      this.display(this.phase);
    }
  }

  /** Releases an unconfirmed capture even when cancelling the running turn fails. */
  async dispose(): Promise<void> {
    if (this.closed) return;
    this.closed = true;
    try { await this.stop(); }
    finally { await this.removeScreen(); }
  }
}
