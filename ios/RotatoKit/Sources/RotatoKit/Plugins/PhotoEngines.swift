import Foundation

/// Words of a photo's title or caption, as tags, so taste and blocking work on photos too.
func captionTags(_ text: String) -> [String] {
    let head = text.split(separator: "(", maxSplits: 1, omittingEmptySubsequences: false).first.map(String.init) ?? text
    let stop: Set<String> = ["the", "and", "from", "with", "view", "file", "jpg", "jpeg", "png"]
    var seen = Set<String>()
    return head.lowercased()
        .components(separatedBy: CharacterSet.letters.union(.decimalDigits).inverted)
        .filter { $0.count > 2 && !stop.contains($0) && seen.insert($0).inserted }
        .prefix(12).map { $0 }
}

// MARK: - Bing

/// Bing's photos of the day (`/HPImageArchive.aspx`): the last 16 days, at 4K. There's no search,
/// so a tag query returns nothing here.
struct BingEngine: PluginEngine {
    func fetchPage(_ r: FetchRequest) async -> [Wallpaper] {
        guard r.query.isBlank else { return [] }
        let base = r.baseUrl
        let market = (r.source.extraConfig["market"] ?? "").ifBlank(r.manifest.extras["market"] ?? "en-US")
        var images: [[String: Any]] = []
        // The archive serves at most 8 days per call; idx 8 reaches the previous 8.
        for idx in [0, 8] {
            let url = "\(base)/HPImageArchive.aspx?format=js&idx=\(idx)&n=8&mkt=\(market.urlEncoded)"
            images += await HTTP.jsonObject(url)?.objs("images") ?? []
        }
        var seen = Set<String>()
        var out: [Wallpaper] = []
        for img in images {
            let urlBase = img.str("urlbase")
            guard !urlBase.isBlank else { continue }
            var id = img.str("startdate")
            if id.isBlank {
                id = urlBase.components(separatedBy: "OHR.").last?.components(separatedBy: "_").first ?? urlBase
            }
            guard !r.exclude.contains(id), r.filters.matches(width: 3840, height: 2160), seen.insert(id).inserted else { continue }
            let title = img.str("title").ifBlank(img.str("copyright"))
            out.append(Wallpaper(
                id: id, source: r.manifest.id.lowercased(),
                thumbUrl: "\(base)\(urlBase)_480x270.jpg",
                sampleUrl: "\(base)\(urlBase)_1920x1080.jpg",
                fullUrl: "\(base)\(urlBase)_UHD.jpg",
                resolution: "3840x2160",
                pageUrl: img.str("copyrightlink").ifBlank("\(base)/"),
                tags: captionTags(title + " " + img.str("copyright"))
            ))
            if out.count >= r.limit { break }
        }
        return out
    }
}

// MARK: - Wikimedia Commons

/// Wikimedia Commons' featured pictures: high-resolution photos, freely licensed. With a query
/// it searches within the featured set; without one it starts at a random point in it.
struct WikimediaEngine: PluginEngine {
    static let category = "Featured_pictures_on_Wikimedia_Commons"
    private let ua = ["User-Agent": "Rotato/1.0 (https://github.com/Alvis1337/rotato)"]

    func fetchPage(_ r: FetchRequest) async -> [Wallpaper] {
        let base = r.baseUrl
        let props = "&prop=imageinfo&iiprop=url%7Csize%7Cmime&iiurlwidth=1280"
        let n = min(max(r.limit, 10), 50)
        func load(_ url: String) async -> [String: Any]? {
            await HTTP.jsonObject(url, headers: ua)?.obj("query")?.obj("pages")
        }
        let pages: [String: Any]?
        if r.query.isBlank {
            // Random entry point: featured pictures sorted by when they were added, from a random
            // past month (a month still to come returned nothing).
            let cal = Calendar(identifier: .gregorian)
            let first = cal.date(from: DateComponents(year: 2008, month: 1, day: 1))!
            let last = cal.date(byAdding: .month, value: -1, to: Date())!
            let pick = Date(timeIntervalSince1970: .random(in: first.timeIntervalSince1970...last.timeIntervalSince1970))
            let ym = cal.dateComponents([.year, .month], from: pick)
            let start = String(format: "%04d-%02d-01T00:00:00Z", ym.year ?? 2008, ym.month ?? 1)
            pages = await load(
                "\(base)/w/api.php?action=query&format=json&generator=categorymembers&gcmtitle=Category:\(Self.category)" +
                "&gcmtype=file&gcmsort=timestamp&gcmstart=\(start)&gcmlimit=\(n)\(props)"
            )
        } else {
            let q = "\(r.query.replacingOccurrences(of: "_", with: " ")) incategory:\(Self.category)"
            let search = "\(base)/w/api.php?action=query&format=json&generator=search&gsrnamespace=6&gsrlimit=\(n)" +
                "&gsrsearch=\(q.urlEncoded)\(props)"
            // A random offset past the end of a narrow search came back empty; start over at 0.
            let offset = Int.random(in: 0...3) * n
            var found: [String: Any]?
            if offset > 0, let p = await load("\(search)&gsroffset=\(offset)"), !p.isEmpty { found = p }
            if found == nil { found = await load(search) }
            pages = found
        }
        guard let pages else { return [] }
        let items: [Wallpaper] = pages.values.compactMap { value in
            guard let page = value as? [String: Any],
                  let info = page.objs("imageinfo")?.first else { return nil }
            let mime = info.str("mime")
            guard mime.hasPrefix("image/"), mime != "image/svg+xml" else { return nil }
            let id = String(page.int("pageid"))
            let w = info.int("width"), h = info.int("height")
            guard !r.exclude.contains(id), r.filters.matches(width: w, height: h) else { return nil }
            let full = info.str("url")
            guard !full.isBlank else { return nil }
            var title = page.str("title")
            if title.hasPrefix("File:") { title.removeFirst(5) }
            if let dot = title.lastIndex(of: ".") { title = String(title[..<dot]) }
            let thumb = info.str("thumburl").ifBlank(full)
            return Wallpaper(
                id: id, source: r.manifest.id.lowercased(), thumbUrl: thumb, sampleUrl: thumb, fullUrl: full,
                resolution: "\(w)x\(h)", pageUrl: info.str("descriptionurl"), tags: captionTags(title)
            )
        }
        return Array(items.shuffled().prefix(r.limit))
    }
}

// MARK: - Unsplash

/// Unsplash (`/photos/random`). Needs a free access key from unsplash.com/developers; photos link
/// back to their photographer's page as Unsplash asks.
struct UnsplashEngine: PluginEngine {
    func fetchPage(_ r: FetchRequest) async -> [Wallpaper] {
        guard !r.source.apiKey.isBlank else { return [] }
        var url = "\(r.baseUrl)/photos/random?count=\(min(max(r.limit, 1), 30))&content_filter=high"
        if !r.query.isBlank { url += "&query=\(r.query.replacingOccurrences(of: "_", with: " ").urlEncoded)" }
        // Phones want tall photos unless the user asked for another shape.
        switch r.filters.aspectRatio {
        case .ANY: break
        case .PORTRAIT, .MY_PHONE: url += "&orientation=portrait"
        default: url += "&orientation=landscape"
        }
        let headers = ["Authorization": "Client-ID \(r.source.apiKey)", "Accept-Version": "v1"]
        guard let arr = await HTTP.jsonArray(url, headers: headers) else { return [] }
        return arr.compactMap { p in
            let id = p.str("id")
            guard !id.isBlank, !r.exclude.contains(id) else { return nil }
            let w = p.int("width"), h = p.int("height")
            guard r.filters.matches(width: w, height: h), let urls = p.obj("urls") else { return nil }
            let full = urls.str("full").ifBlank(urls.str("raw"))
            guard !full.isBlank else { return nil }
            let caption = p.str("alt_description").ifBlank(p.str("description"))
            return Wallpaper(
                id: id, source: r.manifest.id.lowercased(), thumbUrl: urls.str("small"), sampleUrl: urls.str("regular"),
                fullUrl: full, resolution: "\(w)x\(h)", pageUrl: p.obj("links")?.str("html") ?? "",
                tags: captionTags(caption)
            )
        }
    }
}
