import Foundation

/// A patch run started before the install knows its plan. Its result is used
/// only when the verified manifest names the hash its bytes have.
final class EarlyPatch {
    let outputPath: String
    /// Stops this run's downloads without stopping the install's others.
    let downloads = UpdateDownloads()

    private let condition = NSCondition()
    private var result: BundleFileStorageService.PatchResult?
    private var hash: String?
    private var latestProgress: DownloadProgress?
    private var progressHandler: ((DownloadProgress) -> Void)?

    init(outputPath: String) {
        self.outputPath = outputPath
    }

    var isFinished: Bool {
        condition.lock()
        defer { condition.unlock() }
        return result != nil
    }

    /// The hash of the bytes at `outputPath`, once the run applied its patch.
    var outputHash: String? {
        condition.lock()
        defer { condition.unlock() }
        return hash
    }

    func accept(outputHash: String) -> Bool {
        condition.lock()
        hash = outputHash
        condition.unlock()
        return true
    }

    func start(_ body: @escaping () -> BundleFileStorageService.PatchResult) {
        DispatchQueue.global(qos: .userInitiated).async {
            let result = body()
            self.condition.lock()
            self.result = result
            self.condition.broadcast()
            self.condition.unlock()
        }
    }

    /// Keeps the last progress for a waiter that comes later.
    func report(_ progress: DownloadProgress) {
        condition.lock()
        latestProgress = progress
        let handler = progressHandler
        condition.unlock()
        handler?(progress)
    }

    func cancel() {
        downloads.stop()
    }

    func wait(progressHandler: ((DownloadProgress) -> Void)? = nil) -> BundleFileStorageService.PatchResult {
        condition.lock()
        let latest = result == nil ? latestProgress : nil
        self.progressHandler = progressHandler
        condition.unlock()
        if let latest { progressHandler?(latest) }

        condition.lock()
        defer {
            self.progressHandler = nil
            condition.unlock()
        }
        while true {
            if let result { return result }
            condition.wait()
        }
    }
}

/// Files copied from the running bundle before the target's manifest is
/// known, with the hash of each copy's bytes.
final class EarlyStaging {
    struct File {
        let size: Int64
        let hash: String
    }

    private let lock = NSLock()
    private let group = DispatchGroup()
    private var files: [String: File] = [:]
    private var stopped = false

    var isStopped: Bool {
        lock.lock()
        defer { lock.unlock() }
        return stopped
    }

    func start(_ body: @escaping () -> Void) {
        DispatchQueue.global(qos: .userInitiated).async(group: group, execute: body)
    }

    func add(_ path: String, _ file: File) {
        lock.lock()
        files[path] = file
        lock.unlock()
    }

    func stop() {
        lock.lock()
        stopped = true
        lock.unlock()
        group.wait()
    }

    /// Every copied file, once the copies are done.
    func finish() -> [String: File] {
        group.wait()
        return files
    }
}
