// Every string on the landing, English. es.ts must have the same shape.
//
// Paid features (sync, co-watch) are deliberately absent: the landing lists
// what everyone gets. Never call anything "premium" — see CONTEXT.md's
// Entitlement entry; the app has paid features, not a tier.
export const en = {
  meta: {
    title: "Muviss — track every movie and show you watch",
    description:
      "A private, offline-first tracker for movies and TV shows. No sign-up, no social, no ads. Open source, on Android, iOS, desktop and web.",
  },
  nav: { features: "Features", privacy: "Privacy", openSource: "Open source", github: "GitHub" },
  hero: {
    eyebrow: "Movie & TV tracker",
    title: "Know exactly where you left off.",
    lede: "Muviss keeps track of every movie and show you watch — episode by episode, offline, and only on your device. No sign-up, no feed, no ads.",
    github: "View on GitHub",
    seeFeatures: "See what it does",
    shotAlt: "A show's detail screen with its seasons and episode ticks",
  },
  spotlights: [
    {
      id: "status",
      kicker: "Automatic status",
      title: "Tick episodes. Muviss does the rest.",
      body: "You never set a status by hand. Muviss works out whether a title is Not started, Watching, Watched or Finished from the episodes you've actually seen — and whether the show is still airing.",
      shot: "library",
      alt: "The Library screen with titles grouped by watch status",
    },
    {
      id: "next",
      kicker: "Watch next & upcoming",
      title: "Always the right next episode.",
      body: "One list of the shows you're part-way through, each with its next unseen episode and a one-tap tick. Upcoming shows what airs today, this week and later — and it all works offline.",
      shot: "watch-next",
      alt: "The Watch next list with the next episode of each show",
    },
    {
      id: "triage",
      kicker: "Triage",
      title: "Fill your library in minutes.",
      body: "Go through titles one card at a time: not for me, later, watching or caught up. Muviss never asks twice about something you've decided — and if you can't decide yet, snooze it and it comes back when it's due.",
      shot: "triage",
      alt: "A triage card with the four verdict buttons",
    },
    {
      id: "stats",
      kicker: "Your stats",
      title: "See what you really watch.",
      body: "Hours watched, episodes seen, watch streaks, your favourite genres and average rating. Plus what you rewatch most — counted fairly, so a long show can't outrank a film just by being long.",
      shot: "profile-stats",
      alt: "The Profile screen with watch statistics and charts",
    },
  ],
  features: {
    title: "Everything you need to keep track",
    lede: "Everything here is free — no paywall on the basics.",
    items: [
      { icon: "search", title: "Search & discover", body: "Any movie or show from TMDB, plus For you, Popular now and browsing by genre. For you builds on your favorites and highly rated titles, and when your library has fewer than three of them, it adds titles in the genres you like in Your taste. Your genre lists, popular titles and For you open offline with what you saw last. Genre lists and popular titles say so when they are out of date. Refresh fetches new picks and popular titles right away, instead of waiting for the saved copy to go out of date. If you have services in your Taste Profile, On my services shows what is on them, as a shelf and a chip for movies and shows, online only." },
      { icon: "tv", title: "What's next?", body: "Finished something, or not sure what to watch? A short set of questions finds your next pick, from your list or from new titles, and says why it was chosen. Online, it can also look for more like what you just finished. Offline, it picks from your list. Choose how many questions it asks, whether it shows one pick, a short list, or a deck to swipe through in triage, or turn the prompt off, in Settings. You can also say what you like in Settings: genres, formats, streaming services (the ones listed for your region when available, a standard list otherwise), languages and company. The first-run introduction asks about formats, services and company." },
      { icon: "search", title: "Mute what you don't watch", body: "Talk shows, news and reality TV are left out of Discover, your triage deck and What's next? picks by default. Pick any genres to mute in Settings, or show them again with one tap." },
      { icon: "grid", title: "Full-screen artwork", body: "Tap a poster, backdrop or episode still to see it full screen. Swipe through the other images of that same kind (posters, backdrops, or stills from that episode), and pinch or double-tap to zoom." },
      { icon: "list", title: "Cast & crew", body: "See who is in a movie or show and who made it. Open anyone for their biography and everything else they have worked on, with the titles you already have marked, and go straight to any of them. Titles and people also link out to IMDb, Wikipedia and TMDB wherever those sites have an ID for them." },
      { icon: "tv", title: "Where to watch", body: "See which streaming, rental and purchase services carry a title in your region." },
      { icon: "grid", title: "Your library", body: "Filter by status or favourites, sort by date added, rating or title." },
      { icon: "heart", title: "Favourites", body: "Mark the ones you love, independently of how far you've watched." },
      { icon: "list", title: "Custom lists", body: "“Marathon 2026”, “For a rainy day” — make as many lists as you like." },
      { icon: "check", title: "Episode tracking", body: "Per-episode ticks that clearly confirm themselves, season progress, and bulk marks that only tick what has actually aired. Ticking a title you haven't added yet adds it to your library. Specials get their own header, and count toward a show's progress only if you choose that in Settings. With that setting on, a show whose only unseen aired episodes are specials stays in Watch Next. Settings can hide those from Watch Next. On Android 16 and later they can also include them in the assistant's list, which leaves them out by default; that needs Count specials toward progress on, since with it off a show whose regular episodes are all seen is not in Watch Next to begin with. Motion is yours to turn off. Open any aired episode to mark it watched or log a rewatch — if the show isn't in your library yet, it's added for you." },
      { icon: "repeat", title: "Rewatch history", body: "Watched it three times? Muviss remembers every viewing and when it happened." },
      { icon: "star", title: "Ratings & notes", body: "Rate titles and keep a private note on each one." },
      { icon: "bell", title: "New-episode alerts", body: "Get notified when a new episode of a show you follow is out — only if you turn it on. Off until you do.", platforms: "Android · iOS" },
      { icon: "widget", title: "Home-screen widgets", body: "Your next episode on the home screen, with a one-tap tick that says which episode it marked, and undo. With nothing in progress, tap it to open What's next? and pick something.", platforms: "Android · iOS" },
      { icon: "import", title: "Import", body: "Bring your history from Trakt, TV Time or a CSV file." },
      { icon: "export", title: "Back up & restore", body: "Your data is yours: back everything up to a file, restore it on any device, or delete it all." },
      { icon: "export", title: "Device backup", body: "Optionally let iCloud or Google backup include your library, so a new phone picks up where you left off. Off until you turn it on.", platforms: "Android · iOS" },
      { icon: "message", title: "Tell us what to build", body: "Missing something, or something broken? Request a feature or report a problem from Settings. Each opens a short form in your browser, and you decide what to write." },
      { icon: "moon", title: "Light & dark", body: "Follows your system, or pick a theme yourself." },
      { icon: "globe", title: "English & Spanish", body: "The app speaks your language, English or Spanish. Titles, synopses and availability follow the language and country you choose." },
    ],
  },
  privacy: {
    title: "Private by design",
    lede: "Muviss is a personal tool, not a community. Your library lives in a database on your device.",
    points: [
      { title: "Offline-first", body: "Everything you've saved works without a connection." },
      { title: "No sign-up", body: "Install it and start tracking. Nothing to register." },
      { title: "No social", body: "No feeds, no followers, no comments, no public profile." },
      { title: "No ads, no analytics", body: "Only optional crash reports, which you can turn off in Settings, and, on desktop, a check for new versions that stays off until you turn it on." },
    ],
    link: "Read the privacy policy",
  },
  platforms: {
    title: "One app, everywhere you watch",
    lede: "The same Muviss on your phone, your computer and your browser.",
    comingSoon: "Coming soon",
    get: "Get it",
    items: { android: "Android", ios: "iOS", desktop: "macOS · Windows · Linux", web: "Web" },
  },
  openSource: {
    kicker: "Open source",
    title: "Built in the open.",
    body: "Muviss is MIT-licensed. One Kotlin Multiplatform and Compose Multiplatform codebase ships Android, iOS, desktop and web, and every architectural decision is written down as an ADR.",
    repo: "Browse the code",
    adrs: "Read the decisions",
    contribute: "How we work",
  },
  footer: {
    tmdb: "This product uses the TMDB API but is not endorsed or certified by TMDB.",
    justwatch: "Where-to-watch data is provided by JustWatch.",
    privacy: "Privacy policy",
    support: "Support",
    language: "Español",
    license: "MIT licensed",
  },
  support: {
    meta: { title: "Support — Muviss", description: "How to reach the developer of Muviss: email, the in-app forms, or the public issue tracker." },
    title: "Support",
    lede: "Muviss is a one-person project. Here is how to reach the developer, in the order that usually gets the quickest answer.",
    forms: {
      title: "Report a problem or ask for a feature",
      body: "Each opens a short form in your browser, and you decide what to write. What you write may be copied to the public issue tracker, so leave anything private out and use email for that. The same two links are in the app: Settings, then About.",
      bug: "Report a problem",
      feature: "Request a feature",
    },
    issues: {
      title: "Public issue tracker",
      body: "Muviss is open source. Bugs and ideas can also be filed, and followed, on GitHub.",
      link: "Open GitHub issues",
    },
    email: {
      title: "Email",
      body: "For anything the forms do not fit, including a question about your data, the privacy policy, or a request to delete something you sent through a form. Write here rather than in a public issue.",
    },
    privacy: "Privacy policy",
  },
  shotPending: "Screenshot coming soon",
  notFound: { title: "Nothing here", body: "This page doesn't exist.", home: "Back to Muviss" },
};

export type Dictionary = typeof en;
