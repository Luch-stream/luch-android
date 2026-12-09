// SPDX-License-Identifier: GPL-3.0-or-later
// The page a phone opens from a TV's report form (PROTOCOL.md 6c): text, a voice recording and the gallery's photos
// and videos go to the TV, which sends them with the report.
"use strict";
const T = {
  en: {title: "Report a problem", intro: "What you add here joins the report on the TV. Send it from the TV when you are done.",
       hint: "What went wrong?", sendText: "Add this text", record: "Record your voice", stop: "Stop and add",
       media: "Add photos or videos", sending: "sending", added: "added", text: "text",
       err: {type_not_allowed: "this kind of file is not taken", file_too_large: "over 200 MB",
             too_many_files: "12 files at most", event_too_large: "400 MB at most together",
             storage_full: "no room on the TV", not_found: "the report on the TV is closed or sent",
             network: "the TV did not answer", too_large: "too long", empty: "empty"}},
  ru: {title: "Сообщить о проблеме", intro: "Всё, что вы добавите здесь, попадёт в отчёт на телевизоре. Отправьте его с телевизора, когда закончите.",
       hint: "Что пошло не так?", sendText: "Добавить текст", record: "Записать голос", stop: "Остановить и добавить",
       media: "Добавить фото или видео", sending: "отправляется", added: "добавлено", text: "текст",
       err: {type_not_allowed: "такие файлы не принимаются", file_too_large: "больше 200 МБ",
             too_many_files: "не больше 12 файлов", event_too_large: "не больше 400 МБ вместе",
             storage_full: "на телевизоре нет места", not_found: "отчёт на телевизоре закрыт или уже отправлен",
             network: "телевизор не ответил", too_large: "слишком длинно", empty: "пусто"}},
  uk: {title: "Повідомити про проблему", intro: "Усе, що ви додасте тут, потрапить у звіт на телевізорі. Надішліть його з телевізора, коли закінчите.",
       hint: "Що пішло не так?", sendText: "Додати текст", record: "Записати голос", stop: "Зупинити й додати",
       media: "Додати фото або відео", sending: "надсилається", added: "додано", text: "текст",
       err: {type_not_allowed: "такі файли не приймаються", file_too_large: "понад 200 МБ",
             too_many_files: "не більше 12 файлів", event_too_large: "не більше 400 МБ разом",
             storage_full: "на телевізорі немає місця", not_found: "звіт на телевізорі закрито або вже надіслано",
             network: "телевізор не відповів", too_large: "задовго", empty: "порожньо"}},
  it: {title: "Segnala un problema", intro: "Ciò che aggiungi qui entra nel rapporto sulla TV. Invialo dalla TV quando hai finito.",
       hint: "Che cosa non ha funzionato?", sendText: "Aggiungi questo testo", record: "Registra la voce", stop: "Ferma e aggiungi",
       media: "Aggiungi foto o video", sending: "invio", added: "aggiunto", text: "testo",
       err: {type_not_allowed: "questo tipo di file non è accettato", file_too_large: "oltre 200 MB",
             too_many_files: "al massimo 12 file", event_too_large: "al massimo 400 MB insieme",
             storage_full: "nessuno spazio sulla TV", not_found: "il rapporto sulla TV è chiuso o inviato",
             network: "la TV non ha risposto", too_large: "troppo lungo", empty: "vuoto"}},
};
const lang = (navigator.language || "en").slice(0, 2);
const t = T[lang] || T.en;
document.documentElement.lang = T[lang] ? lang : "en";
for (const e of document.querySelectorAll("[data-t]")) e.textContent = t[e.dataset.t];
for (const e of document.querySelectorAll("[data-ph]")) e.placeholder = t[e.dataset.ph];

const list = document.getElementById("list");
function row(label) {
  const d = document.createElement("div");
  d.textContent = label + ": " + t.sending;
  list.prepend(d);
  return d;
}
function send(method, path, body, label) {
  const d = row(label);
  return new Promise(done => {
    const x = new XMLHttpRequest();
    x.open(method, path);
    x.upload.onprogress = e => { if (e.lengthComputable) d.textContent = label + ": " + Math.round(e.loaded * 100 / e.total) + "%"; };
    x.onload = () => {
      let code = "";
      try { code = JSON.parse(x.responseText).error || ""; } catch (e) { /* not JSON */ }
      const ok = x.status === 201;
      d.textContent = label + ": " + (ok ? t.added : (t.err[code] || ("HTTP " + x.status)));
      d.className = ok ? "ok" : "err";
      done(ok);
    };
    x.onerror = () => { d.textContent = label + ": " + t.err.network; d.className = "err"; done(false); };
    x.send(body);
  });
}
function sendFile(file, name) {
  return send("PUT", "file?name=" + encodeURIComponent(name || file.name || "file"), file, name || file.name);
}

document.getElementById("sendText").onclick = async () => {
  const box = document.getElementById("text");
  const v = box.value.trim();
  if (!v) return;
  if (await send("POST", "text", new Blob([v], {type: "text/plain;charset=utf-8"}), t.text)) box.value = "";
};
document.getElementById("media").onchange = async e => {
  for (const f of Array.from(e.target.files)) await sendFile(f);
  e.target.value = "";
};
document.getElementById("audio").onchange = async e => {
  for (const f of Array.from(e.target.files)) await sendFile(f, f.name || "voice");
  e.target.value = "";
};

// The browser's own recorder needs a secure page, which a TV's LAN address is not: then the phone's recorder app.
const canRecord = window.isSecureContext && navigator.mediaDevices && window.MediaRecorder;
const rec = document.getElementById("rec");
if (canRecord) {
  rec.hidden = false;
  let recorder = null, parts = [];
  rec.onclick = async () => {
    if (recorder) { recorder.stop(); return; }
    const stream = await navigator.mediaDevices.getUserMedia({audio: true});
    recorder = new MediaRecorder(stream);
    parts = [];
    recorder.ondataavailable = e => parts.push(e.data);
    recorder.onstop = () => {
      stream.getTracks().forEach(s => s.stop());
      const type = recorder.mimeType || "audio/webm";
      recorder = null;
      rec.textContent = t.record;
      sendFile(new Blob(parts, {type}), type.includes("mp4") ? "voice.m4a" : type.includes("ogg") ? "voice.ogg" : "voice.webm");
    };
    recorder.start();
    rec.textContent = t.stop;
  };
} else {
  document.getElementById("recFile").hidden = false;
}
