# WordPress in November 2026: the PHP end-of-life problem and what it means for the design

*Written 29 November 2026 from two sources. Adam Greenough's article "The Elephant in the Server Room" of 28 November 2026 (adamgreenough.net/blog/wordpress-php-versions), and the Hacker News discussion of it on 29 November, 256 points and 122 comments (news.ycombinator.com/item?id=50683972). The thread is dumped in `hn-50683972-wordpress-php-eol.txt` beside this file. Numbers are the article's unless a commenter is named.*

## 1. The premise, corrected

The figure of "over half of WordPress sites unsupported in January" is about PHP, not WordPress. On 28 November 2026, 53 percent of the sites that report to WordPress.org run a PHP version that loses official support on 1 January 2027, when PHP 8.2's security fixes end. The WordPress version itself is a separate matter, and the article does not claim half the sites run an old WordPress.

The article's own author, posting in the thread as xadz, states the exposure plainly: "Most WordPress exploits come through plugins, not PHP." Old PHP matters because it freezes the plugins. WordPress refuses to update a plugin whose new version needs a newer PHP, so a site on PHP 7.4 keeps the last plugin version that ran there and stops getting that plugin's security fixes.

## 2. The numbers

PHP version shares among sites reporting to WordPress.org, 28 November 2026.

| PHP | Share | Status on 1 January 2027 |
|---|---|---|
| 7.4 | 13.9% | unsupported since 2022 |
| 8.0 | 3.2% | unsupported |
| 8.1 | 8.8% | unsupported |
| 8.2 | 22.1% | unsupported from 1 January |
| 8.3 | 28.3% | supported until end of 2027 |
| 8.4 | 11.3% | supported |
| 8.5 | 7.1% | supported |
| 8.6 | 0.1% | supported |

Derived figures from the article.

| Figure | Value |
|---|---|
| Past official support on 1 January 2027 | 53% |
| Already past support today | 31% |
| Past support a year later if nobody moves | about 81% |
| Past support in March 2015 | 55.1% |
| Peak, December 2022, after 7.4's end of life | 87.3% |
| Top 1,000 plugins declaring PHP 7.4 or older, or no minimum | 94% |
| Top 1,000 plugins requiring PHP 8.0 or newer | 58 |

Two plugin events set the pace. WooCommerce 11.6, due February 2027, requires PHP 8.1, so shops on 7.4 or 8.0 stay on 11.5 and get only severe fixes. Contact Form 7 version 6.2, October 2026, raised its minimum from 7.4 to 8.3 in one step, which excludes about 53 percent of sites, and reviewers reported broken sites after the automatic update.

## 3. The policies that produced the numbers

PHP supports a release for four years, two of bug fixes and two of security fixes, with no long-term release. WordPress drops a PHP version only when fewer than 5 percent of sites run it, and says it will keep doing so. Every minimum WordPress has raised since 2011 was already past PHP's end of life. WordPress 7.0, May 2026, set the minimum at 7.4. At the current rate 7.4 stays above 5 percent until late 2027. The article calls this chicken and egg: WordPress waits for sites to move, and sites wait for WordPress to force them.

The cost falls on developers as well. Core and the popular plugins must run on the oldest supported PHP, so they cannot use union types, match expressions or enums. A commenter, xadz, adds that WordPress dropped PHP 5.6 only in 2023, five years after its end of life.

## 4. The security events of autumn 2026

In October 2026 two critical PHP bugs, called PHP2Shell, were fixed on 21 October after details leaked a day earlier. Some European government sites went offline as a precaution. Official fixes covered 8.2 to 8.5, with source-only patches for 7.4, 8.0 and 8.1. Ubuntu patched back to 5.5, and CloudLinux fixed sixteen versions from 5.2 to 8.5. Wordfence reported over 74,000 blocked attempts and no confirmed break-in. In November seven more critical fixes shipped for 8.2 to 8.5 only, with no source patches for older versions.

Old PHP is still patched by others. Linux distributions patch their own PHP packages on their own schedules. Ondřej Surý's repository backports to 7.4, 8.0 and 8.1. TuxCare sells extended support. Remi Collet publishes patched sources down to 5.6 (commenter smsm42). Kinsta patches 7.4 and 8.0 at no cost; IONOS charges £15.62 a month for it; WP Engine has offered 7.4 extended support since 2022. A patched 7.4 and an unpatched 7.4 report the same version number, so WordPress's Site Health cannot tell them apart.

The hosts' published positions as of 29 November split three ways. Move customers forward: WordPress VIP, Pressable, WP Engine and SiteGround. Remove the old version: WP Cloud removes 8.2 on 15 December. Charge for it: IONOS and GoDaddy.

## 5. What the thread adds

The thread is mostly practitioners. Their findings, with the commenter named.

**The economics of the neglected site.** An owner who commissioned a site without a retainer pays 20 to 100 dollars for an update and three times that for a PHP upgrade, and many will not pay (dotancohen). One freelancer manages over 300 sites and says most will stay on old environments because the clients cannot afford the upgrade (romania1). Another with about 50 old client sites patches what is small and quotes a price for the rest, and finds most clients will not commit to recurring support (LytraX). Shared hosts increasingly charge a fee for an old PHP version (yurishimo).

**Who operates these sites.** The thread agrees that most sites on old PHP sit on shared hosts, and the host does the patching (jeroenhd, TheTrueAres, chinathrow). Shared hosts harden an install "as if the www-data user is already compromised" (hparadiz, confirmed by vntok). One host operator isolates each site with no cross-access and blocks dangerous PHP functions with `disable_functions` (LytraX). The operator of a neglected site is the host, not the owner.

**Plugins are the blocker, not core.** Vanilla WordPress updates itself without trouble; plugins and themes are what break (yurishimo). Compatibility of old plugins and themes with new PHP is "not there" (LytraX). Plugins are towers of unneeded code with no guard clauses, multiplied by millions of blogs (Theodores).

**The mechanics of a PHP upgrade.** PHP 8.0 changed the order of parameters with defaults and turned warnings into errors. PHP 8.2 deprecated dynamic properties on classes. Rector, PHP CS Fixer and PHPStan have rule sets for these (Y-bar, dofm). The "left behind tax" grows with age: old servers end up compiling PHP from source and lack reproducible environments (dofm).

**Model-assisted upgrades, both sides.** One commenter upgraded a few nonprofits' sites, "a tower of plugins", to PHP 8.5 with Claude in about two hours each, and replaced others with a static replica in about an hour (chantepierre). Others reply that legacy systems rely on every bug and side channel, have no staging, and need a skilled operator even with a model (LoganDark, dofm). One holds that the cost of forking and fixing abandoned code is "trending to zero" and the risk of leaving it exposed "trending to 100%" (jasongi).

**Exit routes named.** Static site generation, including spidering the live site into HTML (Joel_Mckay, Dylan16807, preg_match). Managed platforms: wordpress.com, Squarespace, Shopify, Substack (Gigachad, snowwrestler, motionlessveloc). Django with Wagtail (ahmedfromtunis, glaucon). Rewriting on the Slim framework as a step toward another language (dofm).

**Structural critiques.** WordPress's refusal to break anything is "what is slowly killing it" (chantepierre). The project's governance is "a broken fractured community with an unstable person in a position of leverage" (snowwrestler). PHP needs a release supported for decades (patchtopic, CivBase). The maintainers refused for a decade to handle the forwarded-for header (InsidiousWombat), to which others answer that the web server is the right place for it (gsich, xorcist).

**One concrete hazard for the design.** A new core feature, a random-post redirect at `/random`, will expose content of plugins that store private records as custom post types with slugs they assumed were unguessable. One client's plugin generates invoice URLs that way (dawnerd). The point for us is in section 6.

**A claim to reject.** One commenter guesses that 80 percent of the 53 percent are stale sites kept alive by a forgotten hosting line item (dvt). The guess has no data behind it, and the counting method argues against it. The shares count sites that check in with WordPress.org, so every site in the figure is installed, running and reachable. A site that is online is paid for, and a paid site has an owner. An abandoned project is far more likely to be offline than to be in the count.

## 6. What this changes in `docs/design/wordpress.md`

1. **The premise sentence.** Replace "half the sites run an unsupported WordPress" with the PHP figure, and state that the exposure is the plugin freeze that old PHP causes, in the author's words.
2. **The customer is the host.** The neglected site's operator is a shared host that already isolates sites at the operating system level, blocks PHP functions, patches PHP after its end of life, and assumes the web user is compromised. What the host does not have is confinement inside the database. The broker in enforcing mode with default grants is a product for hosts and managed platforms, with the site owner never involved. Section 11's last bullet becomes the main market, not an exception.
3. **The frozen plugin set is the normal case.** WordPress itself freezes the plugins of a site on old PHP. The rewrite-once step of section 7, which assumes a frozen set, matches the population instead of being a special case.
4. **Table-level grants are too coarse.** Most plugins keep their data in the shared core tables, as post types in the posts table, as keys in the post metadata and options tables, and as user metadata. The invoice-as-post-type case shows that a plugin's private records live in a table every plugin may read. The grant model of section 6 needs a row scope on the shared tables: a participant's post types, its option name prefixes, its meta key prefixes. The broker sees the statement and can enforce that scope from its WHERE clause and its values, which a database role cannot.
5. **Detection is a gap we do not fill.** A patched and an unpatched PHP look identical from inside WordPress. The design does not need to know, because the broker protects the database regardless of the PHP version, and that is the argument to make to a host.
6. **The static exit competes with us.** For sites that are only content, spidering to HTML is cheaper than any runtime and ends the maintenance. The design should say that its site is one with transactions, a shop or a membership, where the static exit does not exist.

## 7. Not verified

The PHP shares and the plugin counts are the article's readings of WordPress.org on 28 November 2026 and were not re-read. The hosts' positions are as the article quotes them. The commenters' figures on prices, site counts and upgrade times are their own reports. The claim that most of the affected sites are abandoned is rejected in section 5 for lack of data and because the count covers only running sites.
