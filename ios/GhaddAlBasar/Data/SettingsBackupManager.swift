import Foundation
import UniformTypeIdentifiers
import SwiftUI

/// Versioned local JSON profile persisting enabled apps, Shield/Media settings,
/// Live Stream per-app toggles, and independent gender auditor thresholds across updates.
public struct GhaddSettingsProfile: Codable, Equatable {
    public static let currentSchemaVersion = 1

    public var schemaVersion: Int = currentSchemaVersion
    public var appVersionName: String = GhaddAppMeta.versionName
    public var settings: AppSettings

    public init(settings: AppSettings = AppSettings()) {
        self.schemaVersion = Self.currentSchemaVersion
        self.appVersionName = GhaddAppMeta.versionName
        self.settings = settings
    }
}

public enum SettingsBackupManager {
    public static func encode(_ profile: GhaddSettingsProfile) throws -> Data {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys]
        return try encoder.encode(profile)
    }

    public static func decode(_ data: Data) throws -> GhaddSettingsProfile {
        let profile = try JSONDecoder().decode(GhaddSettingsProfile.self, from: data)
        guard (1...GhaddSettingsProfile.currentSchemaVersion).contains(profile.schemaVersion) else {
            throw NSError(
                domain: "GhaddBackup",
                code: -1,
                userInfo: [NSLocalizedDescriptionKey: "إصدار ملف الإعدادات (\(profile.schemaVersion)) غير مدعوم"]
            )
        }
        return profile
    }
}

public struct GhaddProfileJSONDocument: FileDocument {
    public static var readableContentTypes: [UTType] { [.json] }
    public var jsonData: Data

    public init(profile: GhaddSettingsProfile) {
        self.jsonData = (try? SettingsBackupManager.encode(profile)) ?? Data("{}".utf8)
    }

    public init(configuration: ReadConfiguration) throws {
        self.jsonData = configuration.file.regularFileContents ?? Data()
    }

    public func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: jsonData)
    }
}
