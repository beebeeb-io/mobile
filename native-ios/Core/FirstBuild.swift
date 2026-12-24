import Foundation

/// The first TestFlight build (`BB_FIRST_BUILD` in project.yml): it talks to a server that is older than this app, so what
/// that server cannot do is left out, nothing is for sale, and the 12 words are neither stored in Beebeeb Pass nor read from it.
public enum FirstBuild {
    public static let on = Bundle.main.object(forInfoDictionaryKey: "BBFirstBuild") as? String == "YES"
}
