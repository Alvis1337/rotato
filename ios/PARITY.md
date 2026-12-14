# Parity with the Android app

What the iPhone app has, compared with the Android app in this repository. Update this when
either app gains a feature.

## Ported

- Discover: masonry and square grids, source chips (with per-source NSFW), search with pinned
  searches, Refresh, For you ranking that varies between refreshes and sessions, tag tiers,
  Videos only, Discover Settings sheet, source health
- Never tags, as on Android: Never in either tier always applies; blocked tags go to Gelbooru,
  Moebooru and Wallhaven as `-tag` excludes within their tag limits (retried without them if a
  site refuses); a blocked post's images are never requested, since a URLProtocol on the app's
  one URLSession answers them on the phone and videos check the same gate; strict Never
  filtering skips sources without tags (with "Include them anyway"); saved images stay saved
  and in rotation, with a heads-up when a tag you set to Never is on some
- Taste: tiers for safe and NSFW posts, interest profiles that steer Discover, what Discover
  has learned, co-tags from your saves
- Viewer: info pills, bottom card (Save, Set, Library, Share, Skip), collections, open post,
  save to Photos, screen preview, tags with search, rank and block; videos hold for 2x
- Discover slideshow / one-handed mode: timer for pictures (or off), videos play all the way
  through before it moves on, play/pause ring, controls left or right, chosen buttons, tap the
  edges to turn, keep controls hidden while swiping
- Collections: smart collections, lock behind Face ID, merge, reorder, mosaic covers, fill from
  sources with undo, device photos, multi-select move/copy/remove, per-collection screens,
  interval and NSFW blur skip
- Library: rotation status, colour filters and rainbow order, ratings, duplicates, history,
  stats, Back / Set Now / Add Photos / Save to collection
- Rotation: shuffle with ratings, per-screen pools, night pause, time of day, NSFW home-only,
  content filter, stealth mode, blur and dim effects, smart crop, schedules (weekly and
  seasonal collection switching)
- Daily Pick: one fresh SFW find a day on a widget and, optionally, a notification
- Sources and plugin store, custom stores, install from URL, API keys, Reddit subreddits, the
  photo sources (Bing Daily, Wikimedia Featured, Wallhaven Photos, Unsplash), per-site
  `tagAliases`
- Backups in the Android format, both directions; iPhone backups also carry tag tiers, the
  blacklist, blocked images and profiles in a `taste` section
- Widgets: current wallpaper (Previous, Save, Next) and Daily Pick

## iPhone differences

- Rotation runs through a Shortcuts automation ("Get Rotato Wallpaper" → Set Wallpaper), since
  iOS apps can't set the wallpaper. "Set now" runs the user's shortcut. Schedules apply each
  time the automation runs rather than firing at their start time.
- Daily Pick arrives through background refresh, which iOS times itself, or when the app opens.
- Stealth mode is a Control Center control (iOS 18) and a Shortcuts action instead of a Quick
  Settings tile.
- Locked collections use Face ID or the passcode.
- Smart crop uses Vision saliency instead of ML Kit.

## Not ported yet

- MyAnimeList integration and the anime collection builder
- Sharing a collection as a file, automatic daily backups
- Search extras: commas for "any of" searches, per-source result counts, "More like this"
- Weather rules (needs location), place rules (needs Wi-Fi names, which iOS restricts), now
  playing (iOS only exposes Apple Music's player)

## Android only

Live wallpaper, the screen saver, Quick Settings tiles, foldable features (fold pairs, fold-aware
crops, unfold triggers), Tasker and Routines actions, notification actions, the Wear OS
companion, APK updates.
