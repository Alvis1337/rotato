import CoreGraphics
import Foundation
@testable import RotatoKit

// Checks for the platform-neutral core, runnable without Xcode:
//   swift run RotatoChecks            (offline checks)
//   swift run RotatoChecks --network  (also fetches from the keyless sources)

var failures = 0
func check(_ cond: @autoclosure () -> Bool, _ what: String, file: String = #file, line: Int = #line) {
    if cond() { print("  ok   \(what)") } else { failures += 1; print("  FAIL \(what) (line \(line))") }
}

let tmp = FileManager.default.temporaryDirectory.appendingPathComponent("rotato-checks-\(UUID().uuidString)")
let db = RotatoDatabase(directory: tmp.appendingPathComponent("Data"))
let poolDir = tmp.appendingPathComponent("Pool")
try FileManager.default.createDirectory(at: poolDir, withIntermediateDirectories: true)

print("Query normalisation")
check(normalizeBooruQuery("  Fate/Zero ") == "fate/zero", "booru title keeps punctuation")
check(normalizeBooruQuery("-Steins;Gate  0") == "steins;gate_0", "leading exclude dropped, spaces → _")
check(normalizeUserQuery("Hatsune_Miku_  -Rating:Explicit ~a") == "hatsune_miku -rating:explicit ~a", "user query tokens")
check(normalizeUserQuery(" - ~ ") == "", "bare operators dropped")
check(normalizeTag(" Hatsune Miku ") == "hatsune_miku", "tag normalisation")

print("Media and filters")
check(MediaType.isVideoURL("https://x/y.MP4?x=1"), "mp4 with query is video")
check(MediaType.isVideoURL("https://v.redd.it/abc"), "v.redd.it is video")
check(!MediaType.isVideoURL("https://x/y.jpg"), "jpg not video")
var f = DiscoverFilters(minResolution: .FHD, aspectRatio: .PORTRAIT)
check(!f.matches(width: 1080, height: 1920), "FHD minimum is landscape-sized, as on Android")
check(DiscoverFilters(aspectRatio: .PORTRAIT).matches(width: 1080, height: 1920), "portrait ratio matches")
check(!f.matches(width: 1920, height: 1080), "landscape rejected for portrait")
check(f.matches(width: 0, height: 0), "unknown dimensions pass")
f = DiscoverFilters(minResolution: .MY_PHONE, aspectRatio: .MY_PHONE, phoneScreenWidth: 1179, phoneScreenHeight: 2556)
check(f.matches(width: 1179, height: 2556), "my phone exact")
check(!f.matches(width: 900, height: 1951), "my phone too small")

print("Engine query building")
let gq = GelbooruEngine().buildTagQuery("a b", nsfw: false, extras: ["ratingTag": "safe"], filters: DiscoverFilters(matchAny: true))
check(gq == "( a ~ b ) rating:safe", "gelbooru OR syntax: \(gq)")
let dq = DanbooruEngine().buildTagQuery("a b", nsfw: true, isPremium: false, exclude: ["1"], filters: DiscoverFilters())
check(dq == "a -rating:g", "danbooru free = one tag: \(dq)")
let mq = MoebooruEngine().buildTagQuery("", nsfw: false, filters: DiscoverFilters())
check(mq == "rating:s order:random", "moebooru default: \(mq)")

print("Bundled plugins")
check(PluginCatalog.bundled.count == 13, "13 bundled manifests (\(PluginCatalog.bundled.count))")
check(Set(PluginCatalog.bundled.map(\.id)) == PluginCatalog.bundledIds, "bundled ids match the manifests")
let gelbooru = PluginCatalog.bundled.first { $0.id == "GELBOORU" }
check(gelbooru?.maxTagCount == 2, "gelbooru max tags 2")
check(gelbooru?.requiresCredentials == true, "gelbooru needs credentials")
check(PluginCatalog.bundled.first { $0.id == "RULE34" }?.adultOnly == true, "rule34 adult only")
if let g = gelbooru {
    let roundTrip = try JSONDecoder().decode(PluginManifest.self, from: JSONEncoder().encode(g))
    check(roundTrip == g, "manifest JSON round trip")
}

print("Lenient decoding")
let androidSource = #"[{"type":"SAFEBOORU","enabled":true,"nsfwEnabled":null},{"bad":1},{"pluginId":"REDDIT","instanceId":"Animewallpaper","nsfwEnabled":"false"}]"#
let srcs = LossyDecoding.decodeArray([SourceConfig].self, from: Data(androidSource.utf8)) ?? []
check(srcs.count == 2, "bad source row dropped, old 'type' key read")
check(srcs.last?.nsfwEnabled == false, "string nsfwEnabled read")
let partialSettings = try JSONDecoder().decode(RotatoSettings.self, from: Data(#"{"nsfwMode":true,"filters":{"minResolution":"NOPE"}}"#.utf8))
check(partialSettings.nsfwMode && partialSettings.shuffleMode && partialSettings.filters.minResolution == .ANY, "settings defaults fill gaps")

print("Collections")
let repo = CollectionsRepository(db: db)
let fav = repo.create(name: "Favorites")!
check(repo.create(name: "favorites") == nil, "duplicate name rejected")
let wp = Wallpaper(id: "1", source: "safebooru", thumbUrl: "t", sampleUrl: "s", fullUrl: "https://x/1.jpg", resolution: "100x200", pageUrl: "", tags: ["blue_sky", "Cat Ears"])
check(repo.add(wp, to: fav.id), "add")
check(!repo.add(wp, to: fav.id), "no duplicate add")
let other = repo.create(name: "Other")!
check(repo.copy(entryIds: Set(repo.entries.map(\.id)), to: other.id) == 1, "copy to other")
check(repo.merge(other.id, into: fav.id) == 0, "merge skips duplicates")
check(repo.collections.count == 1, "merged collection deleted")
let smart = repo.create(name: "Ears", smartRule: SmartRule(requireAll: ["cat_ears"]))!
check(repo.refreshSmartCollections() == 1, "smart collection picks up match")
check(repo.entries(in: smart.id).count == 1, "smart entry stored")
check(repo.rename(smart.id, to: "Favorites") == false, "rename to taken name rejected")
repo.move(smart.id, by: -1)
check(repo.collections.first?.id == smart.id, "move collection")

print("Rotation")
let pool = RotationPool(directory: poolDir, db: db)
func makeImage(_ name: String, gray: CGFloat) throws -> URL {
    let ctx = CGContext(data: nil, width: 60, height: 120, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
    ctx.setFillColor(CGColor(red: gray, green: gray, blue: gray, alpha: 1))
    ctx.fill(CGRect(x: 0, y: 0, width: 60, height: 120))
    let url = poolDir.appendingPathComponent(name)
    try WallpaperRenderer.writeJPEG(ctx.makeImage()!, to: url)
    return url
}
let dark = try makeImage("dark.jpg", gray: 0.05)
_ = try makeImage("light.jpg", gray: 0.95)
_ = try makeImage("mid.jpg", gray: 0.6)
check(pool.files().count == 3, "pool lists images")
check(ImageDownloader.isValidImage(at: dark), "jpeg magic bytes valid")
let engine = RotationEngine(db: db, pool: pool)
var seen = Set<String>()
for _ in 0..<12 { seen.insert(try engine.next(for: .home).file.lastPathComponent) }
check(seen.count >= 2, "shuffle visits several images")
let h = db.read(DataFiles.state).history
check(zip(h, h.dropFirst()).allSatisfy { $0.poolFile != $1.poolFile }, "never the same twice in a row")
engine.queue(dark, screens: [.home, .lock])
let qh = try engine.next(for: .home).file, ql = try engine.next(for: .lock).file
check(qh == dark, "queued wallpaper shown on home")
check(ql == dark, "queued wallpaper shown on lock")
check(db.read(DataFiles.state).queuedNext.isEmpty, "queue consumed")
db.update(DataFiles.state) { $0.nsfwFileNames = ["light.jpg", "mid.jpg"] }
db.update(DataFiles.settings) { $0.nsfwHomeOnly = true }
for _ in 0..<5 { let f = try engine.next(for: .lock).file; check(f.lastPathComponent == "dark.jpg", "nsfw kept off lock screen") }
db.update(DataFiles.settings) { $0.nsfwHomeOnly = false; $0.shuffleMode = false }
let seq = try (0..<3).map { _ in try engine.next(for: .home).file.lastPathComponent }
check(Set(seq).count == 3, "sequential walks the pool: \(seq)")
db.update(DataFiles.settings) { $0.autoPause = AutoPauseSettings(nightEnabled: true, nightStartHour: 0, nightEndHour: 0) }
db.update(DataFiles.settings) { $0.autoPause = AutoPauseSettings(nightEnabled: true, nightStartHour: 23, nightEndHour: 22) }
let before = db.read(DataFiles.state).current(for: .home)?.poolFile
let paused = try engine.next(for: .home, automatic: true, now: Calendar.current.date(bySettingHour: 23, minute: 30, second: 0, of: Date())!)
check(paused.paused && paused.file.lastPathComponent == before, "night auto-pause keeps current")
print("Stealth mode")
db.update(DataFiles.settings) { $0.autoPause = AutoPauseSettings(); $0.shuffleMode = true; $0.nsfwMode = true }
let stealthList = repo.create(name: "Stealth")!
repo.add(entries: [CollectionEntry(listId: stealthList.id, sourceId: "mid", source: "device", thumbUrl: "x", fullUrl: "x")])
db.update(DataFiles.state) { $0.nsfwFileNames = [] }
db.update(DataFiles.settings) { $0.stealthCollectionId = stealthList.id; $0.stealthActive = true }
for _ in 0..<4 { let f = try engine.next(for: .home, automatic: false).file; check(f.lastPathComponent == "mid.jpg", "stealth rotates only its collection") }
check(!db.read(DataFiles.settings).effectiveNsfw, "stealth forces NSFW off")
db.update(DataFiles.settings) { $0.stealthActive = false }
check(db.read(DataFiles.settings).effectiveNsfw, "NSFW back after stealth")
db.update(DataFiles.settings) { $0.nsfwMode = false }

let looks = ImageAnalysis.brightness(of: pool.files(), db: db)
check((looks["dark.jpg"] ?? 1) < ImageAnalysis.darkThreshold && (looks["light.jpg"] ?? 0) > 0.8, "brightness analysis")

print("Rendering")
var s = RotatoSettings()
s.filters.phoneScreenWidth = 300; s.filters.phoneScreenHeight = 650
s.wallpaperEffects = WallpaperEffects(blur: 1, dimPercent: 30)
let rendered = try WallpaperRenderer.render(dark, for: .home, settings: s)
check(ImageLoader.pixelSize(rendered) == CGSize(width: 300, height: 650), "rendered to screen size")
s.wallpaperFit = .FIT
let fitted = try WallpaperRenderer.render(dark, for: .lock, settings: s)
check(ImageLoader.pixelSize(fitted) == CGSize(width: 300, height: 650), "fit render size")

print("Never tags")
check(excludeTokens(["a", "b c", "rating:s", "a", "x"], queryTokens: ["x"], budget: 5) == ["-a"], "excludes skip operators, spaces, repeats and searched tags")
let exF = DiscoverFilters(serverExcludeTags: ["gore", "spiders", "hatsune_miku"])
let gx = GelbooruEngine().buildTagQuery("cat", nsfw: false, extras: ["ratingTag": "general"], filters: exF, maxTagCount: 2)
check(gx == "cat -gore rating:general", "gelbooru excludes fit its tag limit: \(gx)")
let mx = MoebooruEngine().buildTagQuery("a b", nsfw: false, filters: exF)
check(mx == "a b -gore -spiders rating:s order:random", "moebooru excludes fit 6 tags: \(mx)")
check(WallhavenEngine().excludes("", exF) == ["-gore", "-spiders"], "wallhaven excludes one-word tags only")
if let kona = PluginCatalog.bundled.first(where: { $0.id == "KONACHAN" }) {
    check(kona.translateQuery("scenery 1girl -solo") == "landscape", "konachan tag aliases: \(kona.translateQuery("scenery 1girl -solo"))")
    check(PluginExecutor.translateExcludes(kona, ["scenery", "solo", "gore"]) == ["landscape", "gore"], "excludes use site spellings")
}
db.update(DataFiles.state) { $0.sfwTagTiers = [:]; $0.nsfwTagTiers = ["gore": .NEVER] }
db.update(DataFiles.settings) { $0.nsfwMode = false; $0.strictNeverSources = true }
var blocklist = ContentBlocklist.load(db: db, nsfw: false)
check(blocklist.tags.contains("gore"), "Never in the NSFW tier applies with NSFW off")
let blockedPost = Wallpaper(id: "9", source: "x", thumbUrl: "https://cdn.example/t9.jpg", sampleUrl: "https://cdn.example/s9.jpg",
                            fullUrl: "https://cdn.example/f9.jpg", resolution: "", pageUrl: "", tags: ["Gore"])
check(blocklist.blocks(blockedPost), "post with a Never tag is blocked")
check(BlockedImageGate.shared.refuses(blockedPost.sampleUrl), "gate refuses the blocked post's images")
let refused = await HTTP.data(blockedPost.fullUrl)
check(refused == nil, "the app's URLSession never fetches a blocked image")
check(blocklist.skipsUntaggedSources, "strict mode on while a tag is Never")
if let wh = PluginCatalog.bundled.first(where: { $0.id == "WALLHAVEN" }), let sb = PluginCatalog.bundled.first(where: { $0.id == "SAFEBOORU" }) {
    check(!blocklist.allowsSource(wh) && blocklist.allowsSource(sb), "strict mode skips untagged sources only")
}
_ = repo.add(blockedPost, to: fav.id)
_ = ContentBlocklist.load(db: db, nsfw: false)
check(!BlockedImageGate.shared.refuses(blockedPost.fullUrl), "saved images load whatever their tags")
check(savedWithNeverTagNotice("gore", db: db)?.hasPrefix("1 saved image") == true, "heads-up counts saved images with the tag")
repo.remove(blockedPost, from: fav.id)
db.update(DataFiles.state) { $0.nsfwTagTiers = [:] }
blocklist = ContentBlocklist.load(db: db, nsfw: false)
check(!BlockedImageGate.shared.refuses(blockedPost.thumbUrl), "taking a tag off Never lets its images load")
check(!blocklist.skipsUntaggedSources, "strict mode idle with nothing blocked")

print("Backups")
db.update(DataFiles.state) {
    $0.sfwTagTiers = ["blue_sky": .LOVE]; $0.nsfwTagTiers = ["gore": .NEVER]
    $0.interestProfiles = [InterestProfile(name: "Calm", includeTags: ["scenery"], excludeTags: ["crowd"], isActive: true)]
}
let backupFile = try BackupService.export(db: db)
let restoredDb = RotatoDatabase(directory: tmp.appendingPathComponent("Restored"))
let summary = try BackupService.restore(from: backupFile, db: restoredDb)
let rs = restoredDb.read(DataFiles.state)
check(rs.nsfwTagTiers["gore"] == .NEVER && rs.sfwTagTiers["blue_sky"] == .LOVE, "tag tiers survive a backup: \(summary)")
check(rs.interestProfiles.first?.name == "Calm", "profiles survive a backup")
let androidBackup = #"{"version":4,"sources":[{"pluginId":"BING","enabled":true}],"preferences":{"nsfwMode":false},"collections":[{"id":"c1","name":"Phone","useAsRotation":true}],"collectionWallpapers":[{"listId":"c1","sourceId":"5","source":"bing","thumbUrl":"t","fullUrl":"https://x/5.jpg"}],"installedPlugins":[{"id":"BING","name":"Bing Daily","protocol":"BING","defaultBaseUrl":"https://www.bing.com"}],"mal":{"username":""}}"#
let androidFile = tmp.appendingPathComponent("android.json")
try Data(androidBackup.utf8).write(to: androidFile)
let fromAndroid = RotatoDatabase(directory: tmp.appendingPathComponent("FromAndroid"))
_ = try BackupService.restore(from: androidFile, db: fromAndroid)
check(fromAndroid.read(DataFiles.plugins).first?.protocol == .BING, "Android backup with a photo source restores its plugin")
check(fromAndroid.read(DataFiles.entries).count == 1 && fromAndroid.read(DataFiles.collections).count == 1, "Android collections and wallpapers restore")
db.update(DataFiles.state) { $0.sfwTagTiers = [:]; $0.nsfwTagTiers = [:]; $0.interestProfiles = [] }

print("Schedules")
var cal = Calendar(identifier: .gregorian)
cal.timeZone = TimeZone(identifier: "UTC")!
// 2026-12-14 is a Monday (weekday 2).
let monday10 = cal.date(from: DateComponents(year: 2026, month: 12, day: 14, hour: 10))!
let morning = ScheduleEntry(id: "m", days: [2, 3, 4, 5, 6], startHour: 9, listIds: ["work"])
let evening = ScheduleEntry(id: "e", days: Set(1...7), startHour: 18, listIds: ["home"])
check(Schedules.active([morning, evening], now: monday10, calendar: cal)?.id == "m", "weekday morning schedule in charge")
let monday7 = cal.date(from: DateComponents(year: 2026, month: 12, day: 14, hour: 7))!
check(Schedules.active([morning, evening], now: monday7, calendar: cal)?.id == "e", "before 9 the evening one from Sunday still runs")
let xmas = ScheduleEntry(id: "x", days: Set(1...7), startHour: 0, listIds: ["xmas"], dateRange: DateRange(startMonth: 12, startDay: 1, endMonth: 12, endDay: 26))
check(Schedules.active([morning, evening, xmas], now: monday10, calendar: cal)?.id == "x", "seasonal schedule wins in its dates")
let june = cal.date(from: DateComponents(year: 2026, month: 6, day: 15, hour: 10))!
check(Schedules.active([morning, evening, xmas], now: june, calendar: cal)?.id == "m", "seasonal sits out of season")
check(DateRange(startMonth: 12, startDay: 20, endMonth: 1, endDay: 5).contains(cal.date(from: DateComponents(year: 2027, month: 1, day: 2))!, calendar: cal), "range wraps the new year")

print("Daily Pick")
check(DailyPick.today(cal.date(from: DateComponents(year: 2026, month: 3, day: 4, hour: 12))!).count == 10, "date key")

print("Videos only")
let vf = DiscoverFilters(minResolution: .UHD, videoOnly: true)
check(vf.matches(width: 640, height: 360, isVideo: true) && !vf.matches(width: 3840, height: 2160), "videos only, and size filters skip video")

print("Discover ordering")
let feedForOrder = DiscoverFeed(db: db)
func post(_ id: String, _ tags: [String]) -> Wallpaper {
    Wallpaper(id: id, source: "x", thumbUrl: "", sampleUrl: "", fullUrl: "https://x/\(id).jpg", resolution: "", pageUrl: "", tags: tags)
}
var loveFirst = 0, mehFirst = 0, orders = Set<[String]>()
for _ in 0..<300 {
    let o = await feedForOrder.order([post("1", ["meh"]), post("2", ["plain"]), post("3", ["love_it"])],
                                     boost: ["love_it"], demote: ["meh"], forYou: false, weights: [:])
    if o.first?.id == "3" { loveFirst += 1 }
    if o.first?.id == "1" { mehFirst += 1 }
    orders.insert(o.map(\.id))
}
check(loveFirst > 150 && mehFirst < loveFirst / 3, "loved tags usually lead, disliked rarely (\(loveFirst) vs \(mehFirst) of 300)")
check(orders.count > 1, "the order varies between batches")

print("MyAnimeList")
let aot = MalAnimeEntry(title: "Shingeki no Kyojin: The Final Season", score: 9, englishTitle: "Attack on Titan: Final Season",
                        japaneseTitle: "進撃の巨人 The Final Season")
let aotQueries = AnimeTagResolver.candidateQueries(aot)
check(aotQueries.contains("attack_on_titan") && aotQueries.contains("shingeki_no_kyojin"), "season suffixes dropped: \(aotQueries.prefix(4))")
check(AnimeTagResolver.fallbackQuery(aot) == "shingeki_no_kyojin", "fallback searches the romaji title")
check(AnimeTagResolver.japaneseNames(aot).contains("進撃の巨人"), "Japanese name without its season")
check(AnimeTagResolver.japaneseNames(MalAnimeEntry(title: "x", japaneseTitle: "【推しの子】 第2期")).contains("推しの子"), "Japanese brackets and 第2期 dropped")
check(AnimeTagResolver.candidateQueries(MalAnimeEntry(title: "Mob Psycho 100")).contains("mob_psycho_100"), "a number that's part of the name is kept")
check(AnimeTagResolver.candidateQueries(MalAnimeEntry(title: "Pokémon")).first == "pokemon", "accents dropped")
check(AnimeTagResolver.candidateQueries(MalAnimeEntry(title: "進撃の巨人")).isEmpty, "Japanese script isn't searched as a tag")
let malJson: [String: Any] = ["data": [["node": ["title": "Sousou no Frieren", "alternative_titles": ["en": "Frieren", "ja": "葬送のフリーレン", "synonyms": ["Frieren at the Funeral"]],
                                                  "main_picture": ["medium": "m", "large": "l"], "start_season": ["year": 2023], "media_type": "tv"],
                                        "list_status": ["status": "completed", "score": 10]]]]
let parsed = MALClient.parse(malJson, status: "completed")
check(parsed.first?.displayTitle == "Frieren" && parsed.first?.japaneseTitle == "葬送のフリーレン" && parsed.first?.picture == "l" && parsed.first?.score == 10,
      "anime list parsed")
let androidList = #"{"id":"a1","name":"Frieren","malConfig":{"animeTitle":"Sousou no Frieren","animeQuery":"sousou_no_frieren","characterTags":[],"sourcePluginId":"","sourceInstanceId":"","fillCount":25,"matchAny":false,"autoAddToLibrary":true,"minResolution":"ANY","aspectRatio":"ANY","useMalFilter":false}}"#
let malList = try JSONDecoder().decode(WallpaperCollection.self, from: Data(androidList.utf8))
check(malList.isMalManaged && malList.malConfig?.sourcePluginId == nil && malList.malConfig?.nsfwOverride == nil, "Android anime collection settings load")
check(malList.malConfig?.booruQuery == "sousou_no_frieren", "anime collection searches its series tag")
var withChars = malList.malConfig!
withChars.characterTags = ["frieren", "Fern"]
check(withChars.booruQuery == "frieren fern", "picked characters are searched instead")
let reencoded = String(data: try JSONEncoder().encode(malList), encoding: .utf8) ?? ""
check(reencoded.contains("\"sourcePluginId\":\"\"") && reencoded.contains("\"animeTitle\""), "saved in Android's shape")
db.update(DataFiles.mal) { $0.entries = parsed; $0.filterMinScore = 10 }
check(db.read(DataFiles.mal).filteredEntries.count == 1, "min score filter")
db.update(DataFiles.mal) { $0.filterMinScore = 0 }

print("Search extras")
let plain = SourceConfig(pluginId: "SAFEBOORU")
check(DiscoverFeed.queries(for: plain, explicit: "cat_ears, fox_ears|cat_ears", malQueries: []) == ["cat_ears", "fox_ears"], "commas mean any of")
check(DiscoverFeed.queries(for: plain, explicit: "", malQueries: ["frieren"]).contains("frieren"), "MAL shows drive the general feed")
check(DiscoverFeed.queries(for: plain, explicit: "", malQueries: ["frieren"]).contains(""), "plus a general search so it doesn't run dry")
check(SourceCoverage(name: "Safebooru", found: 12, asked: true).label == "Safebooru 12", "coverage label")

print("Sharing a collection")
let shared = try BackupService.shareCollection(fav.id, db: db)
check(shared != nil, "collection written to a file")
let receiver = RotatoDatabase(directory: tmp.appendingPathComponent("Receiver"))
SourcesRepository(db: receiver).setPluginEnabled("SAFEBOORU", true)
let receiverSources = receiver.read(DataFiles.sources)
let importSummary = try BackupService.restore(from: shared!, db: receiver)
check(receiver.read(DataFiles.collections).map(\.name) == ["Favorites"], "imported as its own collection: \(importSummary)")
check(receiver.read(DataFiles.entries).count == repo.entries(in: fav.id).filter { !$0.isDeviceImage }.count, "its wallpapers come along")
check(receiver.read(DataFiles.sources) == receiverSources, "sources untouched by a shared collection")
_ = try BackupService.restore(from: shared!, db: receiver)
check(receiver.read(DataFiles.collections).count == 1, "importing twice adds to the same collection")

print("Weather, place and now playing")
check(WeatherKind.fromWmo(63) == .RAIN && WeatherKind.fromWmo(0) == .CLEAR && WeatherKind.fromWmo(75) == .SNOW && WeatherKind.fromWmo(96) == .STORM, "WMO codes")
let rainy = repo.create(name: "Rainy")!
repo.add(entries: [CollectionEntry(listId: rainy.id, sourceId: "light", source: "device", thumbUrl: "x", fullUrl: "x")])
let atWork = repo.create(name: "Work")!
repo.add(entries: [CollectionEntry(listId: atWork.id, sourceId: "dark", source: "device", thumbUrl: "x", fullUrl: "x")])
db.update(DataFiles.contextRules) { s in
    s.weatherEnabled = true; s.weatherRules = [WeatherKind.RAIN.rawValue: rainy.id]; s.cachedKind = .CLEAR; s.cachedAt = nowMillis()
    s.placeEnabled = true; s.placeRules = [PlaceRule(name: "Work", collectionId: atWork.id)]
}
check(ContextRules.overrideListId(db: db) == nil, "no rule for this weather and no place yet")
PlaceRules.setCurrentPlace("work", db: db)
check(ContextRules.overrideListId(db: db) == atWork.id, "place rule (names match any case)")
db.update(DataFiles.contextRules) { $0.cachedKind = .RAIN }
check(ContextRules.overrideListId(db: db) == rainy.id, "weather wins over place")
for _ in 0..<3 {
    let f = try engine.next(for: .home, automatic: false, override: [rainy.id]).file
    check(f.lastPathComponent == "light.jpg", "rotation draws from the rule's collection")
}
db.update(DataFiles.contextRules) { $0.cachedAt = nowMillis() - 7 * 3600_000 }
check(ContextRules.overrideListId(db: db) == atWork.id, "an old weather reading stops counting")
db.write(DataFiles.schedules, [ScheduleEntry(id: "all-year", days: Set(1...7), startHour: 0, listIds: [fav.id],
                                              dateRange: DateRange(startMonth: 1, startDay: 1, endMonth: 12, endDay: 31))])
check(ContextRules.overrideListId(db: db) == nil, "a seasonal schedule wins over both")
db.write(DataFiles.schedules, [])
PlaceRules.setCurrentPlace(PlaceRules.elsewhere, db: db)
check(ContextRules.overrideListId(db: db) == nil, "elsewhere with no rule leaves rotation")
check(ContextRules.referencedListIds(db: db) == [rainy.id, atWork.id], "rule collections are downloaded ahead")
let rules = [ArtistRule(artist: "YOASOBI", collectionId: "y"), ArtistRule(artist: "Aimer", collectionId: "a")]
check(NowPlayingRules.rule(for: "yoasobi", in: rules)?.collectionId == "y", "artist rule, any case")
check(NowPlayingRules.rule(for: "Aimer feat. Someone", in: rules)?.collectionId == "a", "artist named among several")
check(NowPlayingRules.rule(for: "Someone & Others", in: rules) == nil, "no rule for other artists")
db.update(DataFiles.contextRules) { $0 = ContextRulesState() }
db.update(DataFiles.contextRules) { $0.nowPlayingEnabled = true; $0.artistRules = [ArtistRule(artist: "YOASOBI", collectionId: rainy.id)] }
if case .collection(let id)? = NowPlaying.decide(PlayingTrack(artist: "YOASOBI", album: "x", title: "y", art: nil), db: db) {
    check(id == rainy.id, "now playing uses the artist's collection")
} else { check(false, "now playing uses the artist's collection") }
check(NowPlaying.decide(PlayingTrack(artist: "Other", album: "x", title: "y", art: nil), db: db) == nil, "no art and no rule: rotate as usual")
let cover = CGContext(data: nil, width: 300, height: 300, bitsPerComponent: 8, bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
cover.setFillColor(CGColor(red: 0.9, green: 0.2, blue: 0.3, alpha: 1)); cover.fill(CGRect(x: 0, y: 0, width: 300, height: 300))
let artFile = try NowPlaying.renderAlbumArt(cover.makeImage()!, for: .home, settings: RotatoSettings())
check(ImageLoader.thumbnail(artFile, maxPixel: 4000)?.height == Int(WallpaperRenderer.defaultScreen.height), "album art rendered at screen size")
db.update(DataFiles.contextRules) { $0 = ContextRulesState() }

if CommandLine.arguments.contains("--network") {
    print("Live sources")
    for id in ["SAFEBOORU", "KONACHAN", "YANDERE", "ZEROCHAN", "WALLHAVEN", "DANBOORU", "REDDIT"] {
        guard let m = PluginCatalog.bundled.first(where: { $0.id == id }) else { continue }
        let source = SourceConfig(pluginId: id, instanceId: id == "REDDIT" ? "Animewallpaper" : "", enabled: true)
        let page = await PluginExecutor.fetchPage(FetchRequest(manifest: m, source: source, query: "", nsfw: false, limit: 10))
        let good = page.filter { $0.fullUrl.hasPrefix("http") && !$0.id.isEmpty }
        if id == "REDDIT" && good.isEmpty {
            // Reddit refuses unauthenticated JSON from some networks (HTTP 403); not a parsing failure.
            print("  note REDDIT: no posts (Reddit may be blocking this network)")
            continue
        }
        check(!good.isEmpty, "\(id): \(page.count) posts, e.g. \(good.first?.fullUrl ?? "-")")
        if id == "SAFEBOORU", let first = good.first {
            let dl = await ImageDownloader.download(first.fullUrl)
            check(dl != nil && ImageDownloader.extFromBytes(dl!.data) != nil, "download real image (\(dl?.ext ?? "-"), \(dl?.data.count ?? 0) bytes)")
            let tagged = await PluginExecutor.fetchPage(FetchRequest(manifest: m, source: source, query: "blue_sky", nsfw: false, limit: 5))
            check(!tagged.isEmpty && tagged.allSatisfy { $0.tags.contains("blue_sky") }, "tag search returns tagged posts")
        }
    }
    print("Live Discover feed")
    let feedDb = RotatoDatabase(directory: tmp.appendingPathComponent("FeedData"))
    let cat = PluginCatalog(db: feedDb)
    cat.installAllBundled()
    SourcesRepository(db: feedDb).setPluginEnabled("SAFEBOORU", true)
    SourcesRepository(db: feedDb).setPluginEnabled("KONACHAN", true)
    feedDb.update(DataFiles.settings) { $0.discoverBatchSize = 10 }
    let live = DiscoverFeed(db: feedDb)
    let b1 = await live.next(initial: true)
    let b2 = await live.next(initial: false)
    let all = b1.items + b2.items
    check(b1.items.count == 20, "initial batch is double size (\(b1.items.count))")
    check(Set(all.map(\.key)).count == all.count, "no duplicates across batches (\(all.count))")
    check(Set(all.map(\.source)).count == 2, "sources interleave: \(Set(all.map(\.source)))")
    check(feedDb.read(DataFiles.state).seenKeys.count == all.count, "seen keys recorded")
    await live.reset(query: "blue_sky")
    let searched = await live.next(initial: true)
    check(!searched.items.isEmpty && searched.items.allSatisfy { $0.tags.contains("blue_sky") }, "search feed (\(searched.items.count))")
    feedDb.update(DataFiles.settings) { $0.nsfwMode = true }
    await live.reset(query: "")
    let nsfwBatch = await live.next(initial: true)
    check(nsfwBatch.noResults == .noSources, "safe-only sources sit out in NSFW mode")

    let store = try? await PluginCatalog(db: db).fetchStore(PluginCatalog.storeIndexURL)
    check((store?.entries.count ?? 0) > 0, "plugin store index (\(store?.entries.count ?? 0) entries)")
}

try? FileManager.default.removeItem(at: tmp)
print(failures == 0 ? "\nAll checks passed." : "\n\(failures) check(s) failed.")
exit(failures == 0 ? 0 : 1)
