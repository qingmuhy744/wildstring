import Foundation

struct BuildIdentity: Sendable {
    let version: String?
    let build: String?
    let commitSHA: String?
    let commitTime: String?
    let dirty: Bool

    static let current = BuildIdentity(info: Bundle.main.infoDictionary ?? [:])

    init(info: [String: Any]) {
        func value(_ key: String) -> String? {
            guard let text = info[key] as? String, !text.isEmpty, !text.hasPrefix("$(") else { return nil }
            return text
        }
        version = value("WILDSTRING_RELEASE_VERSION") ?? value("CFBundleShortVersionString")
        build = value("CFBundleVersion")
        commitSHA = value("WILDSTRING_GIT_SHA")
        commitTime = value("WILDSTRING_COMMIT_TIME")
        dirty = value("WILDSTRING_DIRTY") == "true"
    }

    var displayVersion: String? {
        guard var result = version else { return nil }
        if let build { result += "+\(build)" }
        if dirty { result += " dirty" }
        return result
    }
}
