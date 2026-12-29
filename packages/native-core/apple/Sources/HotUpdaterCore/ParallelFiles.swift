import Foundation

/// Runs small file operations on a few threads. Each one mostly waits on the
/// file system, and a wider fan-out takes cores from the app's own threads.
enum ParallelFiles {
    static var width: Int { max(1, min(4, ProcessInfo.processInfo.activeProcessorCount - 2)) }

    static func forEach(count: Int, _ body: (Int) -> Bool) {
        guard count > 0 else { return }
        let lock = NSLock()
        var next = 0
        DispatchQueue.concurrentPerform(iterations: min(width, count)) { _ in
            while true {
                lock.lock()
                let index = next
                next += 1
                lock.unlock()
                guard index < count else { return }
                let goOn = autoreleasepool { body(index) }
                if !goOn {
                    lock.lock()
                    next = count
                    lock.unlock()
                    return
                }
            }
        }
    }
}
