import { Capacitor, registerPlugin } from "@capacitor/core";
import {
  MAX_BACKUP_BYTES,
  MAX_NOTEBOOK_BYTES,
  serializeNotebook,
  textChunks,
  utf8Size,
  emptyNotebook,
  validateNotebook,
  type Notebook,
} from "./model";
type Snapshot = { revision: number; notebook: Notebook };
type Transfer = { text: string } | { token: string; bytes: number };
interface DeviceStore {
  append(options: {
    token: string;
    offset: number;
    text: string;
    backup: boolean;
  }): Promise<void>;
  readChunk(options: {
    token: string;
  }): Promise<{ data: string; done: boolean }>;
  closeRead(options: { token: string }): Promise<void>;
  load(): Promise<{ revision: number; payload: string | null; token?: string }>;
  save(options: {
    revision: number;
    payload?: string;
    token?: string;
    bytes?: number;
  }): Promise<{ revision: number }>;
  exportFile(
    options: Transfer & {
      name: string;
      destination?: "phone" | "drive";
    },
  ): Promise<{ bytes: number; verified: boolean }>;
  importFile(): Promise<{ token: string }>;
}
export const deviceStore = registerPlugin<DeviceStore>("NotedNotebook");
const native = () => Capacitor.getPlatform() === "android";
// Keep both directions of the Capacitor bridge bounded. Split on Unicode
// boundaries on write and decode UTF-8 incrementally across provider reads.
const CHUNK = 128 * 1024;
async function upload(text: string, backup: boolean): Promise<Transfer> {
  if (text.length <= CHUNK) return { text };
  const token = crypto.randomUUID();
  let offset = 0;
  for (const chunk of textChunks(text)) {
    await deviceStore.append({ token, offset, text: chunk, backup });
    offset += utf8Size(chunk);
  }
  return { token, bytes: offset };
}

async function receive(token: string, limit: number) {
  const decoder = new TextDecoder("utf-8", { fatal: true });
  const parts: string[] = [];
  let size = 0;
  try {
    while (true) {
      const { data, done } = await deviceStore.readChunk({ token });
      const bytes = Uint8Array.from(atob(data), (c) => c.charCodeAt(0));
      size += bytes.length;
      if (size > limit || (!done && !bytes.length))
        throw new Error("Invalid transfer size.");
      parts.push(decoder.decode(bytes, { stream: !done }));
      if (done) return parts.join("");
    }
  } finally {
    await deviceStore.closeRead({ token });
  }
}

export async function importBackup() {
  return receive((await deviceStore.importFile()).token, MAX_BACKUP_BYTES);
}

let opening: Promise<IDBDatabase>;
function database() {
  return (opening ??= new Promise((resolve, reject) => {
    const request = indexedDB.open("noted-personal-test", 1);
    request.onupgradeneeded = () =>
      request.result.createObjectStore("notebook");
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
    request.onblocked = () =>
      reject(new Error("Close other Noted Personal tabs and try again."));
  }));
}
export async function loadNotebook(): Promise<Snapshot> {
  if (native()) {
    const data = await deviceStore.load();
    const payload = data.token
      ? await receive(data.token, MAX_NOTEBOOK_BYTES)
      : data.payload;
    return {
      revision: data.revision,
      notebook: payload
        ? validateNotebook(JSON.parse(payload))
        : emptyNotebook(),
    };
  }
  const db = await database();
  return new Promise((resolve, reject) => {
    const tx = db.transaction("notebook", "readonly");
    const request = tx.objectStore("notebook").get("current");
    tx.oncomplete = () => {
      try {
        const data = request.result;
        resolve(
          data
            ? {
                revision: data.revision,
                notebook: validateNotebook(data.notebook),
              }
            : { revision: 0, notebook: emptyNotebook() },
        );
      } catch (error) {
        reject(error);
      }
    };
    tx.onerror = () => reject(tx.error);
  });
}
export async function saveNotebook(
  notebook: Notebook,
  revision: number,
): Promise<number> {
  const checked = validateNotebook(notebook);
  const payload = serializeNotebook(checked);
  if (native()) {
    const transfer = await upload(payload, false);
    return (
      await deviceStore.save({
        revision,
        ...("text" in transfer ? { payload } : transfer),
      })
    ).revision;
  }
  const db = await database();
  return new Promise((resolve, reject) => {
    const tx = db.transaction("notebook", "readwrite");
    const store = tx.objectStore("notebook");
    const read = store.get("current");
    let conflict = false;
    read.onsuccess = () => {
      if ((read.result?.revision ?? 0) !== revision) {
        conflict = true;
        tx.abort();
        return;
      }
      store.put({ revision: revision + 1, notebook: checked }, "current");
    };
    tx.oncomplete = () => resolve(revision + 1);
    tx.onabort = tx.onerror = () =>
      reject(
        conflict
          ? new Error(
              "Another copy changed this notebook. Reopen it before saving.",
            )
          : (tx.error ?? new Error("Could not save. Check available storage.")),
      );
  });
}
export async function downloadBackup(
  text: string,
  destination: "phone" | "drive" = "phone",
) {
  const name =
    "Noted-Personal-" + new Date().toISOString().slice(0, 10) + ".json";
  if (native()) {
    const result = await deviceStore.exportFile({
      ...(await upload(text, true)),
      name,
      destination,
    });
    if (
      result?.verified !== true ||
      !result.bytes ||
      result.bytes !== utf8Size(text)
    )
      throw new Error(
        "The backup was not verified. Your notebook is unchanged. Please create a new backup.",
      );
    return result.bytes;
  }
  if (destination === "drive")
    throw new Error(
      "Google Drive backup is available in the Android app. You can save a phone backup here.",
    );
  const url = URL.createObjectURL(
    new Blob([text], { type: "application/json" }),
  );
  const a = document.createElement("a");
  a.href = url;
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 30000);
  return new TextEncoder().encode(text).length;
}
