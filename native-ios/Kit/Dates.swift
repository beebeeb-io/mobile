import Foundation

/// The dates as the frames write them, in the app's language whatever the iPhone's region is.
public extension Date {
    /// 24-hour, "09:12".
    var clockTime: String { formatted(.verbatim("\(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits)", timeZone: .current, calendar: .current)) }
    /// "28 Oct", with the year when it is not this year.
    var dayText: String {
        let thisYear = Calendar.current.isDate(self, equalTo: .now, toGranularity: .year)
        let style = Date.FormatStyle(locale: Locale(identifier: "en_GB")).day().month(.abbreviated)
        return formatted(thisYear ? style : style.year())
    }
    /// In a list: "Just now", "Today, 09:12", "Yesterday", the weekday this week, then the day.
    var listText: String {
        let calendar = Calendar.current
        if abs(timeIntervalSinceNow) < 60 { return "Just now" }
        if calendar.isDateInToday(self) { return "Today, \(clockTime)" }
        if calendar.isDateInYesterday(self) { return "Yesterday" }
        let days = calendar.dateComponents([.day], from: calendar.startOfDay(for: self), to: calendar.startOfDay(for: .now)).day ?? 99
        if days > 0 && days < 7 { return formatted(Date.FormatStyle(locale: Locale(identifier: "en_GB")).weekday(.wide)) }
        return dayText
    }
    /// In details: the day with its time when that is recent, else the day.
    var detailText: String {
        if Calendar.current.isDateInToday(self) { return "Today, \(clockTime)" }
        if Calendar.current.isDateInYesterday(self) { return "Yesterday, \(clockTime)" }
        return formatted(Date.FormatStyle(locale: Locale(identifier: "en_GB")).day().month(.abbreviated).year())
    }
}
