import BeebeebUIKit
import SwiftUI

/// Colours one line at a time: comments, strings, numbers, keywords and the names being defined. Not a parser.
struct Syntax {
    private struct Language {
        let name: String
        var comment: [String] = []
        var block: (String, String)?
        var quotes = "\"'"
        var keywords = ""
    }

    private static let c = ("/*", "*/")
    private static let js = "async await break case catch class const continue default delete do else export extends false finally for from function if import in instanceof let new null of return static super switch this throw true try typeof undefined var void while yield"
    private static let languages: [String: Language] = [
        "py": Language(name: "Python", comment: ["#"], keywords: "and as assert async await break class continue def del elif else except False finally for from global if import in is lambda None nonlocal not or pass raise return True try while with yield"),
        "go": Language(name: "Go", comment: ["//"], block: c, quotes: "\"'`", keywords: "break case chan const continue default defer else fallthrough for func go goto if import interface map package range return select struct switch type var nil true false"),
        "rs": Language(name: "Rust", comment: ["//"], block: c, quotes: "\"", keywords: "as async await break const continue crate else enum extern false fn for if impl in let loop match mod move mut pub ref return self Self static struct super trait true type unsafe use where while"),
        "ts": Language(name: "TypeScript", comment: ["//"], block: c, quotes: "\"'`", keywords: js + " interface type enum implements private public protected readonly"),
        "tsx": Language(name: "TypeScript", comment: ["//"], block: c, quotes: "\"'`", keywords: js + " interface type enum implements private public protected readonly"),
        "js": Language(name: "JavaScript", comment: ["//"], block: c, quotes: "\"'`", keywords: js),
        "java": Language(name: "Java", comment: ["//"], block: c, keywords: "abstract boolean break case catch class continue default do else enum extends false final finally for if implements import instanceof int interface new null package private protected public return static super switch this throw throws true try void while"),
        "kt": Language(name: "Kotlin", comment: ["//"], block: c, keywords: "as break class continue data do else false for fun if in interface is null object override package private return sealed super this throw true try typealias val var when while import"),
        "swift": Language(name: "Swift", comment: ["//"], block: c, quotes: "\"", keywords: "actor as async await break case catch class continue default defer do else enum extension false for func guard if import in init let nil private protocol public return self static struct switch throw throws true try var where while"),
        "c": Language(name: "C", comment: ["//"], block: c, keywords: "break case char const continue default do double else enum extern float for goto if int long return short signed sizeof static struct switch typedef union unsigned void volatile while"),
        "cpp": Language(name: "C++", comment: ["//"], block: c, keywords: "auto bool break case catch char class const continue default delete do double else enum false float for if int long namespace new nullptr private protected public return static struct switch template this throw true try typename using virtual void while"),
        "h": Language(name: "C header", comment: ["//"], block: c, keywords: "class const enum extern int char void struct typedef static unsigned return"),
        "cs": Language(name: "C#", comment: ["//"], block: c, keywords: "abstract as async await base bool break case catch class const continue default do else enum false finally for foreach if in int interface namespace new null override private protected public readonly return static string struct switch this throw true try using var void while"),
        "rb": Language(name: "Ruby", comment: ["#"], keywords: "alias and begin break case class def do else elsif end ensure false for if in module next nil not or redo rescue retry return self super then true undef unless until when while yield require"),
        "php": Language(name: "PHP", comment: ["//", "#"], block: c, keywords: "abstract array as break case catch class const continue default do echo else elseif extends false final for foreach function if implements interface namespace new null private protected public return static switch throw true try use while"),
        "sh": Language(name: "Shell", comment: ["#"], keywords: "case do done elif else esac fi for function if in local return then until while export"),
        "sql": Language(name: "SQL", comment: ["--"], block: c, keywords: "select from where insert into values update set delete create table drop alter join left right inner outer on group by order having limit and or not null primary key as distinct SELECT FROM WHERE INSERT INTO VALUES UPDATE SET DELETE CREATE TABLE DROP ALTER JOIN LEFT RIGHT INNER OUTER ON GROUP BY ORDER HAVING LIMIT AND OR NOT NULL PRIMARY KEY AS DISTINCT"),
        "css": Language(name: "CSS", block: c, keywords: "important media import"),
        "toml": Language(name: "TOML", comment: ["#"], keywords: "true false"),
        "ini": Language(name: "INI", comment: [";", "#"]),
        "dockerfile": Language(name: "Dockerfile", comment: ["#"], keywords: "FROM RUN CMD LABEL EXPOSE ENV ADD COPY ENTRYPOINT VOLUME USER WORKDIR ARG AS"),
        "json": Language(name: "JSON", quotes: "\"", keywords: "true false null"),
        "yaml": Language(name: "YAML", comment: ["#"], keywords: "true false null"),
        "yml": Language(name: "YAML", comment: ["#"], keywords: "true false null"),
        "xml": Language(name: "XML", block: ("<!--", "-->"), quotes: "\""),
        "html": Language(name: "HTML", block: ("<!--", "-->"), quotes: "\""),
    ]

    private static let keyword = Color.solid(light: 0xAD3DA4, dark: 0xFF7AB2)
    private static let string = Color.solid(light: 0xC41A16, dark: 0xFF8170)
    private static let number = Color.solid(light: 0x1C00CF, dark: 0xD9C97C)
    private static let named = Color.solid(light: 0x326D74, dark: 0x6BDFFF)
    private static let comment = Color.solid(light: 0x5D6C79, dark: 0x7F8C98)

    /// What the head calls the file: the language, else plain text.
    static func name(_ ext: String) -> String { languages[ext]?.name ?? (ext == "log" ? "Log" : "Text") }

    private let language: Language?
    private let keywords: Set<String>
    private var inBlock = false
    private var last = ""

    init(_ ext: String) {
        language = Self.languages[ext]
        keywords = Set((language?.keywords ?? "").split(separator: " ").map(String.init))
    }

    mutating func colour(_ line: Substring) -> AttributedString {
        guard let language else { return AttributedString(line.isEmpty ? " " : String(line)) }
        var out = AttributedString()
        var plain = ""
        var rest = line
        func add(_ text: Substring, _ colour: Color, italic: Bool = false) {
            out += AttributedString(plain)
            plain = ""
            var part = AttributedString(String(text))
            part.foregroundColor = colour
            if italic { part.inlinePresentationIntent = .emphasized }
            out += part
        }
        while let first = rest.first {
            var end = rest.index(after: rest.startIndex)
            if inBlock, let block = language.block {
                if let close = rest.range(of: block.1) {
                    end = close.upperBound
                    inBlock = false
                } else {
                    end = rest.endIndex
                }
                add(rest[..<end], Self.comment, italic: true)
            } else if let block = language.block, rest.hasPrefix(block.0) {
                inBlock = true
                end = rest.index(rest.startIndex, offsetBy: block.0.count)
                add(rest[..<end], Self.comment, italic: true)
            } else if language.comment.contains(where: { rest.hasPrefix($0) }) {
                end = rest.endIndex
                add(rest, Self.comment, italic: true)
            } else if language.quotes.contains(first) {
                var escaped = false
                while end < rest.endIndex {
                    let c = rest[end]
                    end = rest.index(after: end)
                    if c == first && !escaped { break }
                    escaped = c == "\\" && !escaped
                }
                add(rest[..<end], Self.string)
            } else if first.isLetter || first == "_" || first.isNumber {
                end = rest.firstIndex { !($0.isLetter || $0.isNumber || $0 == "_" || (first.isNumber && $0 == ".")) } ?? rest.endIndex
                let word = String(rest[..<end])
                if first.isNumber {
                    add(rest[..<end], Self.number)
                } else if keywords.contains(word) {
                    add(rest[..<end], Self.keyword)
                } else if ["def", "func", "fun", "fn", "function", "class", "struct", "enum", "interface", "protocol", "trait", "type"].contains(last) {
                    add(rest[..<end], Self.named)
                } else {
                    plain += word
                }
                last = word
            } else {
                plain.append(first)
            }
            rest = rest[end...]
        }
        out += AttributedString(plain)
        return line.isEmpty ? AttributedString(" ") : out
    }
}
