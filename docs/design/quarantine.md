# Quarantine: one plugin, its own runtime

*30 November 2026. What the measurements of I1, I2, I5, I6, I8 and I9 add up to. Not built. The numbers
quoted are from one test bed; the design they imply has never been run.*

## 1. What it is

One plugin runs in a long-lived PHP worker of its own. Everything else, including WordPress, stays where it
is. The plugin's hooks are dispatched to the worker and its calls into WordPress come back. Nothing else
about the site changes.

Not every plugin: one, chosen because the audit priced it. Isolating all of them was measured and is dead,
at 22,443 cross-participant hook calls a page view.

## 2. The two processes

**The host** holds WordPress, the broker's drop-in, and every plugin that is not quarantined. In place of
the quarantined plugin it holds a stub: a must-use plugin that registers, on that plugin's behalf, each hook
the plugin would have registered on. That list is observed in learning mode, which already records it for
the hook policy, so it is not guessed.

**The guest** holds the plugin's own files, the libraries it vendors, and a shim where WordPress would be.
It does not load WordPress. That matters because of what a runtime costs by what it loads: a plugin's own
files are about four megabytes of PHP heap, and all of WordPress with 27 plugins is 290 megabytes private.
A guest that loaded WordPress would be unaffordable; a guest that does not is nearly free.

The shim has two halves. The pure helpers are copied in: translation, escaping, array and string
utilities, the things with no state. Contact Form 7's five most frequent calls into WordPress are `__()`,
`esc_html()`, `apply_filters()`, `add_action()` and `wp_parse_args()`, and three of the five are in this
half and cost nothing. The state accessors are stubs that send a message: `get_option`, `update_option`,
`get_post`, and the rest. I8 counted how many: 27 of 53 for Classic Editor, 38 of 62 for Duplicate Post,
41 of 88 for the importer, 50 of 155 for Contact Form 7.

## 3. The protocol

Two messages, both synchronous, both carrying copies.

*Host to guest:* this hook fired with these arguments. The guest runs the plugin's callbacks and returns
the value. I9 tested exactly this semantics without a boundary, by bracketing 51 of a plugin's hooks with a
serialise and unserialise, and the pages came back byte for byte apart from a cache plugin's timestamp.

*Guest to host:* call this WordPress function with these arguments. The host runs it and returns the
result.

The second direction is the part worth noticing. The guest's `get_option` arrives at the host inside the
same request and the same transaction, so the quarantined plugin's reads and writes land in the request
span and meet the policy exactly as they would in process. The boundary does not route around the broker.
It feeds it.

**Handles for what cannot be copied.** I9 found one: `WP_REST_Server`, handed to `rest_api_init`, which
holds route closures and has no serialisation. The host sends an opaque identifier instead and the guest's
shim turns method calls on it into messages. That is the same device as `wpdb`, which is a handle to
something on the other side rather than a copy of it.

## 4. What it refuses rather than solves

**A mutation by reference that the caller expects to see.** A filter returns its value, so a filter is
safe. An action that modifies `&$arg` in place is not: the guest mutates a copy. I9 found none in Contact
Form 7's 51 hooks. The plugins whose hooks carry objects and references are the large ones, and they are not
quarantine candidates, but the same test against WooCommerce's hooks is the measurement that would settle
whether this is a footnote or a wall.

**A WordPress function the shim does not have.** The stub throws, loudly, and the audit records it. It does
not return null and let the plugin carry on, because a shim that fails open is worse than no shim.

**A direct call from another plugin into this one.** Across the boundary the function does not exist. How
often plugins call each other directly is unmeasured, and it is the gap in this design that nothing in the
day's work has sized.

## 5. The lifecycle

A warm pool, one worker per quarantined plugin per site, pre-forked so the cold cost of 1.63 seconds is
paid once rather than per request. Supervised with a timeout and a memory bound declared in advance, which
is the BEAM property PHP lacks and the only way to survive a plugin that loops. A crash fails the request,
not the site.

## 6. What it buys, in the order it can be sold

1. **Library conflicts stop existing.** Eight libraries on the bed are vendored at differing versions by
   two plugins each, with the class name going to whichever loaded first. Two plugins in two runtimes each
   get their own. This is a daily pain with a visible cause, and it is measurable on any site before
   anything is built.
2. **A timeout and a memory bound per plugin.** Nothing in process can give this.
3. **A crash is contained.** The request fails and the site stands.
4. **The four interference classes of I5 close for that plugin.** Last, because it is the hardest of the
   four to sell and the easiest to doubt.

## 7. The smallest thing worth building

One plugin, the hook stub in the host, a warm worker, the thirty-function shim, and the traffic oracle run
with the pages compared byte for byte. That is I3 of the isolation plan, scoped by the measurements rather
than guessed at. It produces two numbers nobody has: calls per request in each direction, and the page time
with the boundary in place.

Until it exists, everything above is arithmetic.
