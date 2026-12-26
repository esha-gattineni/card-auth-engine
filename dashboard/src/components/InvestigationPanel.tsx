import type { Investigation } from '../lib/api'

const CAUSES: Record<string, string> = {
  payment_id_changed: 'It came under a different payment ID',
  never_charged: 'The shop never charged it',
  charge_missing_from_file: 'The network left our charge out',
  record_arrived_late: 'The network’s record came late',
  charged_after_decline: 'Charged after we declined it',
  unknown_payment: 'A payment we never saw',
  sent_twice: 'The network sent it twice',
  charge_not_recorded: 'Our books missed this charge',
  charged_over_limit: 'Charged more than allowed',
  books_have_wrong_amount: 'Our books have the wrong amount',
  charged_after_cancel: 'Charged after it was cancelled',
  already_fixed: 'Already fixed since',
  unclear: 'Not clear from the records',
}

const ADVICE: Record<Investigation['recommendation'], string> = {
  correct_books: 'Correct our books',
  ask_network: 'Ask the network to fix it',
  note_only: 'Leave a note, nothing else to do',
  person_must_look: 'Look at this one yourself',
}

/** The AI's answer. Its text comes from outside, so it's only ever shown as text. */
export function InvestigationPanel({ answer }: { answer: Investigation }) {
  return (
    <section aria-label="AI investigation" className="mt-3 rounded-md bg-desk/60 p-3 text-sm">
      <p className="font-semibold">{CAUSES[answer.cause] ?? answer.cause}</p>
      <p className="mt-1 max-w-[70ch]">{answer.summary}</p>
      <p className="mt-2 font-semibold">What it looked at</p>
      <ul className="mt-1 space-y-1">
        {answer.evidence.map((e) => (
          <li key={e.id}>
            <span className="font-receipt text-xs break-all text-ink-soft">{e.id}</span> {e.says}
          </li>
        ))}
      </ul>
      <p className="mt-2">
        <span className="font-semibold">Suggestion:</span> {ADVICE[answer.recommendation]}
      </p>
      <p className="mt-2 text-xs text-ink-soft">Written by AI, so check it. It can’t change anything. You decide.</p>
    </section>
  )
}
