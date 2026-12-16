"""Compaction: when a conversation outgrows the context window, the model writes notes on the older
part and is from then on given the notes in place of those messages. Every message stays in the chat.

What makes it cheap: the request for the notes is the conversation exactly as the model was last
given it, with one message added at the end, so llama-server reuses what it has already read and
only has to write. For that the request keeps the same instructions, tools and thinking level.
"""

# Share of the room for a prompt that the newest messages may take word for word after a compaction.
# The rest is free again, so the next compaction is a long way off and the model's cache of the
# conversation stays valid in between.
KEEP = 0.30
# Room for writing the notes, the model's thinking about them included.
MAX_TOKENS = 8192
MIN_CHARS = 80  # anything shorter is not a usable set of notes

PROMPT = """\
This conversation is getting too long for the context window. Write the notes that will replace \
everything above this message. Whoever continues the conversation will have only these notes and \
the few most recent messages, so the notes must carry everything needed to carry on without asking again.

Use these headings and leave out any that would be empty:

## Goal
What the user is trying to get done, in their own words where the wording matters.

## Instructions and preferences
Everything the user asked for about how to work or how to answer. Keep each one.

## Facts and decisions
What was established or decided: exact names, numbers, versions, paths, commands, URLs.

## Code and files
The files and code that matter: their names, what is in them, and the exact current text of \
anything still being worked on.

## Done so far
What was tried and how it turned out, including what failed and why.

## Open
Questions not yet answered and what comes next.

Be exact rather than short: copy identifiers, figures, error messages and quoted wording as they \
are. Add nothing that was not said. Write in the language of the conversation. Do not address \
anyone and do not continue the conversation: output the notes and nothing else."""

AGAIN = ("\n\nThe first message above already holds notes from an earlier shortening. Carry over "
         "everything in them that still holds, brought up to date by what came after.")

NOTES_HEAD = "Notes on the earlier part of this conversation, which was shortened to fit the context window:\n\n"


def request_text(cfg, has_notes, focus, words):
    """The message that asks for the notes. words: about how long they may get."""
    text = (cfg.get("compact_prompt") or "").strip() or PROMPT
    text += (f"\n\nThe notes may run to about {words} words. If that is not enough, let go of the oldest "
             "and least important detail first.")
    if has_notes:
        text += AGAIN
    if focus:
        text += "\n\nPay particular attention to: " + focus.strip()
    return text


def notes_message(compaction):
    return {"role": "user", "content": NOTES_HEAD + compaction["text"]}


def split_point(roles, sizes, extra, keep, force=False):
    """Where the part that stays word for word begins.

    roles, sizes: per stored message still given to the model, its role and its size in tokens;
    extra: tokens that come after them in any case (the searches of the reply being written).
    The kept part begins at one of the user's messages and is as long as fits in `keep` tokens;
    the last of the user's messages and what follows it always stay. With force, a conversation
    that would be kept whole is cut before its last exchange instead.

    Returns the index of the first kept message; 0 means there is nothing to write notes on.
    """
    users = [i for i, role in enumerate(roles) if role == "user"]
    if not users:
        return 0
    split = users[-1]
    for i in reversed(users):
        if sum(sizes[i:]) + extra > keep:
            break
        split = i
    if split == 0 and force:
        split = users[-1]
    return split


def view(compaction):
    """What the app is told about a chat's notes."""
    if not compaction:
        return None
    return {key: compaction.get(key) for key in ("upto", "text", "at", "messages", "before", "after", "focus", "took", "read", "cached")}
