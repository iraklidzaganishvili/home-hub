import { createLabeler, openMail } from "./lib/labeler";
import { createSuggester, forever } from "./lib/suggest";

const path = "data/mail.db";
const model = process.env.MAIL_MODEL ?? "claude-haiku-5-5";

// Labels data/mail.db, which mail-sync.service fills. The app server reads the labels and notifies the phone.
const label = createLabeler({ db: openMail(path), model });
console.log("[mail] labeler on");

// Offers real deadlines for the agenda. A loop of its own: whatever happens there, labelling and mail alerts go on.
const suggest = createSuggester({ path, agenda: process.env.AGENDA_JSON ?? "data/agenda.json", model });

await Promise.all([forever("mail", label, 10_000), forever("suggest", suggest, 15_000)]);
