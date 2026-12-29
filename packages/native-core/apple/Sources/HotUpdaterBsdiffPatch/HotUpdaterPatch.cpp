#include "include/HotUpdaterPatch.h"

#include <climits>
#include <cstdint>
#include <string>

#include <algorithm>
#include <bzlib.h>
#include <cerrno>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <pthread.h>
#include <sys/stat.h>
#include <system_error>
#include <thread>
#include <unistd.h>
#include <vector>

namespace {
constexpr size_t kBzipChunkSize = 64 * 1024;
constexpr size_t kPatchHeaderSize = 24;

int64_t ReadOfft(const uint8_t *bytes) {
  uint64_t value = 0;
  for (size_t index = 0; index < 8; index += 1) {
    value |= (static_cast<uint64_t>(bytes[index]) << (index * 8));
  }

  if ((value & (1ULL << 63)) == 0) {
    return static_cast<int64_t>(value);
  }

  return -static_cast<int64_t>(value & ~(1ULL << 63));
}

bool CheckedAddInt64(int64_t left, int64_t right, int64_t *result) {
  if ((right > 0 && left > INT64_MAX - right) ||
      (right < 0 && left < INT64_MIN - right)) {
    return false;
  }
  *result = left + right;
  return true;
}

/// Decodes the blocks of one bzip2 stream on several threads. Each block is
/// compressed on its own and checked by its own CRC, so a block copied into a
/// stream of its own decodes by itself. `Open` declines a stream it cannot
/// split, and the caller then decodes it front to back.
class ParallelBzipReader {
 public:
  ~ParallelBzipReader() {
    {
      std::lock_guard<std::mutex> lock(mutex_);
      stopped_ = true;
    }
    changed_.notify_all();
    for (auto &worker : workers_) worker.join();
  }

  bool Open(std::vector<uint8_t> stream) {
    stream_ = std::move(stream);
    if (stream_.size() < 14 || memcmp(stream_.data(), "BZh", 3) != 0 ||
        stream_[3] < '1' || stream_[3] > '9' || !FindBlocks()) {
      return false;
    }
    const unsigned cores = std::thread::hardware_concurrency();
    const size_t threads = std::min<size_t>(
        std::min<size_t>(4, cores > 2 ? cores - 2 : 1), blocks_.size());
    // One block, or one thread, gains nothing over the plain decoder.
    if (threads < 2) return false;
    window_ = threads * 2;
    // The caller waits for these threads, so they run at its priority.
    const qos_class_t priority = qos_class_self();
    try {
      for (size_t index = 0; index < threads; index += 1) {
        workers_.emplace_back([this, priority] {
          pthread_set_qos_class_self_np(priority, 0);
          Work();
        });
      }
    } catch (const std::system_error &) {
      // The threads that did start decode everything; none started is a no.
      return !workers_.empty();
    }
    return true;
  }

  bool Read(uint8_t *target, size_t length) {
    while (length > 0) {
      if (position_ == current_.size()) {
        if (!NextBlock()) return false;
        continue;
      }
      const size_t count = std::min(length, current_.size() - position_);
      memcpy(target, current_.data() + position_, count);
      position_ += count;
      target += count;
      length -= count;
    }
    return true;
  }

 private:
  struct Block {
    size_t beginBit;  // At the block's magic.
    size_t endBit;
    std::vector<uint8_t> output;
    bool done = false;
    bool failed = false;
  };

  static constexpr uint64_t kBlockMagic = 0x314159265359ULL;
  static constexpr uint64_t kEndMagic = 0x177245385090ULL;
  static constexpr uint64_t kMagicMask = (1ULL << 48) - 1;

  uint32_t Bits(size_t bit, unsigned count) const {
    uint32_t value = 0;
    for (unsigned index = 0; index < count; index += 1, bit += 1) {
      value = (value << 1) | ((stream_[bit / 8] >> (7 - bit % 8)) & 1);
    }
    return value;
  }

  /// Blocks start at any bit, after a 48-bit magic. The same bits can occur
  /// inside a block, however unlikely; the stream's CRC, combined from the
  /// blocks', tells.
  bool FindBlocks() {
    // The values the third byte up can have when a magic ends in the scanned
    // byte, at any of its 8 bit offsets: most bytes need no closer look.
    bool candidates[256] = {};
    for (const uint64_t magic : {kBlockMagic, kEndMagic}) {
      for (int shift = 0; shift < 8; shift += 1) {
        candidates[(magic >> (16 - shift)) & 0xFF] = true;
      }
    }
    const size_t totalBits = stream_.size() * 8;
    std::vector<size_t> starts;
    size_t end = 0;
    uint64_t bits = 0;
    for (size_t byte = 4; byte < stream_.size() && end == 0; byte += 1) {
      bits = (bits << 8) | stream_[byte];
      if (byte < 4 + 5 || !candidates[(bits >> 16) & 0xFF]) continue;
      for (int shift = 7; shift >= 0; shift -= 1) {
        const size_t endOfMagic = (byte + 1) * 8 - shift;
        if (endOfMagic < 32 + 48) continue;
        const uint64_t magic = (bits >> shift) & kMagicMask;
        if (magic == kBlockMagic) {
          starts.push_back(endOfMagic - 48);
        } else if (magic == kEndMagic && endOfMagic + 32 <= totalBits &&
                   totalBits - (endOfMagic + 32) < 8) {
          end = endOfMagic - 48;
          break;
        }
      }
    }
    if (end == 0 || starts.empty() || starts.front() != 32) return false;

    uint32_t combined = 0;
    for (size_t index = 0; index < starts.size(); index += 1) {
      const size_t stop = index + 1 < starts.size() ? starts[index + 1] : end;
      if (stop < starts[index] + 48 + 32) return false;
      combined = ((combined << 1) | (combined >> 31)) ^ Bits(starts[index] + 48, 32);
      blocks_.push_back(Block{starts[index], stop, {}});
    }
    return combined == Bits(end + 48, 32);
  }

  /// The block as a whole stream: header, its bits, end magic, and its CRC.
  std::vector<uint8_t> SingleBlockStream(const Block &block) const {
    std::vector<uint8_t> result(stream_.begin(), stream_.begin() + 4);
    const size_t bitCount = block.endBit - block.beginBit;
    result.reserve(4 + bitCount / 8 + 16);
    const size_t firstByte = block.beginBit / 8;
    const unsigned shift = block.beginBit % 8;
    const size_t wholeBytes = bitCount / 8;
    for (size_t index = 0; index < wholeBytes; index += 1) {
      unsigned value = stream_[firstByte + index] << shift;
      if (shift != 0) value |= stream_[firstByte + index + 1] >> (8 - shift);
      result.push_back(static_cast<uint8_t>(value));
    }
    uint64_t pending = 0;
    unsigned pendingBits = 0;
    auto append = [&](uint32_t value, unsigned count) {
      pending = (pending << count) | value;
      pendingBits += count;
      while (pendingBits >= 8) {
        pendingBits -= 8;
        result.push_back(static_cast<uint8_t>(pending >> pendingBits));
      }
    };
    const unsigned restBits = bitCount % 8;
    if (restBits > 0) append(Bits(block.beginBit + wholeBytes * 8, restBits), restBits);
    append(static_cast<uint32_t>(kEndMagic >> 24), 24);
    append(static_cast<uint32_t>(kEndMagic & 0xFFFFFF), 24);
    append(Bits(block.beginBit + 48, 32), 32);
    if (pendingBits > 0) append(0, 8 - pendingBits);
    return result;
  }

  static bool Decode(std::vector<uint8_t> input, std::vector<uint8_t> *output) {
    bz_stream stream{};
    if (BZ2_bzDecompressInit(&stream, 0, 0) != BZ_OK) return false;
    stream.next_in = reinterpret_cast<char *>(input.data());
    stream.avail_in = static_cast<unsigned>(input.size());
    output->resize(1024 * 1024);
    size_t produced = 0;
    int status = BZ_OK;
    while (status == BZ_OK) {
      if (produced == output->size()) output->resize(output->size() * 2);
      const size_t room = output->size() - produced;
      stream.next_out = reinterpret_cast<char *>(output->data() + produced);
      stream.avail_out = static_cast<unsigned>(room);
      status = BZ2_bzDecompress(&stream);
      produced += room - stream.avail_out;
      if (status == BZ_OK && stream.avail_in == 0 && stream.avail_out != 0) break;
    }
    BZ2_bzDecompressEnd(&stream);
    output->resize(produced);
    return status == BZ_STREAM_END;
  }

  void Work() {
    while (true) {
      size_t index;
      {
        std::unique_lock<std::mutex> lock(mutex_);
        // The window bounds how many decoded blocks wait in memory.
        changed_.wait(lock, [this] {
          return stopped_ || next_ >= blocks_.size() || next_ < consumed_ + window_;
        });
        if (stopped_ || next_ >= blocks_.size()) return;
        index = next_;
        next_ += 1;
      }
      std::vector<uint8_t> output;
      bool decoded = false;
      try {
        decoded = Decode(SingleBlockStream(blocks_[index]), &output);
      } catch (const std::bad_alloc &) {
      }
      {
        std::lock_guard<std::mutex> lock(mutex_);
        blocks_[index].output = std::move(output);
        blocks_[index].failed = !decoded;
        blocks_[index].done = true;
      }
      changed_.notify_all();
    }
  }

  bool NextBlock() {
    std::unique_lock<std::mutex> lock(mutex_);
    if (consumed_ >= blocks_.size()) return false;
    Block &block = blocks_[consumed_];
    changed_.wait(lock, [&block] { return block.done; });
    if (block.failed) return false;
    current_ = std::move(block.output);
    position_ = 0;
    consumed_ += 1;
    lock.unlock();
    changed_.notify_all();
    return true;
  }

  std::vector<uint8_t> stream_;
  std::vector<Block> blocks_;
  std::vector<std::thread> workers_;
  std::mutex mutex_;
  std::condition_variable changed_;
  size_t window_ = 0;
  size_t next_ = 0;
  size_t consumed_ = 0;
  bool stopped_ = false;
  std::vector<uint8_t> current_;
  size_t position_ = 0;
};

bool ReadBzipExactly(BZFILE *bz2,
                     void *buffer,
                     size_t length,
                     const char **error) {
  auto *bytes = reinterpret_cast<uint8_t *>(buffer);
  size_t offset = 0;

  while (offset < length) {
    int bz2err = BZ_OK;
    int request = static_cast<int>(
        std::min<size_t>(length - offset, static_cast<size_t>(INT_MAX)));
    int read = BZ2_bzRead(&bz2err, bz2, bytes + offset, request);
    if (bz2err != BZ_OK && bz2err != BZ_STREAM_END) {
      if (error) {
        *error = "Failed to read bzip stream";
      }
      return false;
    }

    if (read <= 0) {
      if (error) {
        *error = "Unexpected end of ENDSLEY/BSDIFF43 stream";
      }
      return false;
    }

    offset += static_cast<size_t>(read);
    if (bz2err == BZ_STREAM_END && offset < length) {
      if (error) {
        *error = "Unexpected end of ENDSLEY/BSDIFF43 stream";
      }
      return false;
    }
  }

  return true;
}

bool WriteAll(FILE *file, const uint8_t *buffer, size_t length, const char **error) {
  size_t written = 0;
  while (written < length) {
    size_t result = fwrite(buffer + written, 1, length - written, file);
    if (result == 0) {
      if (error) {
        *error = "Failed to write patch output";
      }
      return false;
    }
    written += result;
  }
  return true;
}

/// Reads the base file through a cache of pages. A patch names tens of
/// thousands of short ranges that step back and forth over a few regions.
class BaseReader {
 public:
  BaseReader(int fd, int64_t size)
      : fd_(fd), size_(size), bytes_(kPageSize * kPageCount), pages_(kPageCount, -1) {}

  /// Bytes outside the file read as zero.
  bool ReadAt(int64_t offset, uint8_t *target, size_t count, const char **error) {
    while (count > 0) {
      size_t length = count;
      if (offset < 0 || offset >= size_) {
        if (offset < 0 && offset + static_cast<int64_t>(count) > 0) {
          length = static_cast<size_t>(-offset);
        }
        memset(target, 0, length);
      } else {
        const int64_t page = offset / static_cast<int64_t>(kPageSize);
        const uint8_t *bytes = Page(page);
        if (bytes == nullptr) {
          if (error) {
            *error = "Failed to read base file";
          }
          return false;
        }
        const size_t skipped = static_cast<size_t>(offset % static_cast<int64_t>(kPageSize));
        length = std::min(count, PageLength(page) - skipped);
        memcpy(target, bytes + skipped, length);
      }
      target += length;
      count -= length;
      offset += static_cast<int64_t>(length);
    }
    return true;
  }

 private:
  static constexpr size_t kPageSize = 16 * 1024;
  static constexpr size_t kPageCount = 128;

  size_t PageLength(int64_t page) const {
    return static_cast<size_t>(std::min<int64_t>(
        static_cast<int64_t>(kPageSize), size_ - page * static_cast<int64_t>(kPageSize)));
  }

  const uint8_t *Page(int64_t page) {
    const size_t slot = static_cast<size_t>(page) % kPageCount;
    uint8_t *bytes = bytes_.data() + slot * kPageSize;
    if (pages_[slot] == page) return bytes;
    pages_[slot] = -1;
    const size_t length = PageLength(page);
    size_t filled = 0;
    while (filled < length) {
      const ssize_t read = pread(
          fd_, bytes + filled, length - filled,
          static_cast<off_t>(page * static_cast<int64_t>(kPageSize) + static_cast<int64_t>(filled)));
      if (read < 0 && errno == EINTR) continue;
      if (read <= 0) return nullptr;
      filled += static_cast<size_t>(read);
    }
    pages_[slot] = page;
    return bytes;
  }

  const int fd_;
  const int64_t size_;
  std::vector<uint8_t> bytes_;
  std::vector<int64_t> pages_;
};

/// The rest of `file` from its current position.
bool ReadRest(FILE *file, std::vector<uint8_t> *bytes) {
  struct stat info {};
  const long position = ftell(file);
  if (position < 0 || fstat(fileno(file), &info) != 0 || info.st_size < position) {
    return false;
  }
  bytes->resize(static_cast<size_t>(info.st_size - position));
  return fread(bytes->data(), 1, bytes->size(), file) == bytes->size();
}
}  // namespace

extern "C" int HotUpdaterApplyPatch(const char *patchPath, const char *basePath,
                                   const char *outputPath, const char **error) {
  FILE *patchFile = nullptr;
  FILE *outputFile = nullptr;
  BZFILE *bz2 = nullptr;
  int baseFd = -1;
  bool success = false;
  const std::string tempOutputPath = std::string(outputPath) + ".tmp";

  auto cleanup = [&]() {
    if (bz2 != nullptr) {
      int bz2err = BZ_OK;
      BZ2_bzReadClose(&bz2err, bz2);
      bz2 = nullptr;
    }
    if (patchFile != nullptr) {
      fclose(patchFile);
      patchFile = nullptr;
    }
    if (baseFd >= 0) {
      close(baseFd);
      baseFd = -1;
    }
    if (outputFile != nullptr) {
      fclose(outputFile);
      outputFile = nullptr;
    }
    if (!success) {
      unlink(tempOutputPath.c_str());
    }
  };

  auto fail = [&](const char *patchError) {
    if (error) {
      *error = patchError;
    }
    cleanup();
    return 0;
  };

  patchFile = fopen(patchPath, "rb");
  if (patchFile == nullptr) {
    return fail("Failed to open patch file");
  }

  uint8_t header[kPatchHeaderSize];
  if (fread(header, 1, sizeof(header), patchFile) != sizeof(header)) {
    return fail("Invalid ENDSLEY/BSDIFF43 header");
  }

  if (memcmp(header, "ENDSLEY/BSDIFF43", 16) != 0) {
    return fail("Invalid ENDSLEY/BSDIFF43 header");
  }

  int64_t newSize = ReadOfft(header + 16);

  if (newSize < 0) {
    return fail("Negative ENDSLEY/BSDIFF43 target size");
  }

  if (static_cast<uint64_t>(newSize) > SIZE_MAX) {
    return fail("Target file is too large");
  }

  baseFd = open(basePath, O_RDONLY);
  if (baseFd < 0) {
    return fail("Failed to open base file");
  }

  struct stat baseStat {};
  if (fstat(baseFd, &baseStat) != 0) {
    return fail("Failed to stat base file");
  }

  unlink(tempOutputPath.c_str());
  outputFile = fopen(tempOutputPath.c_str(), "wb");
  if (outputFile == nullptr) {
    return fail("Failed to open patch output file");
  }
  setvbuf(outputFile, nullptr, _IOFBF, 256 * 1024);

  ParallelBzipReader parallel;
  std::vector<uint8_t> compressed;
  const bool isParallel =
      ReadRest(patchFile, &compressed) && parallel.Open(std::move(compressed));
  if (!isParallel) {
    int bz2err = BZ_OK;
    if (fseek(patchFile, kPatchHeaderSize, SEEK_SET) == 0) {
      bz2 = BZ2_bzReadOpen(&bz2err, patchFile, 0, 0, nullptr, 0);
    }
    if (bz2 == nullptr || bz2err != BZ_OK) {
      return fail("Failed to initialize bzip stream");
    }
  }
  auto readPatch = [&](uint8_t *target, size_t length) {
    if (!isParallel) return ReadBzipExactly(bz2, target, length, error);
    if (parallel.Read(target, length)) return true;
    if (error) {
      *error = "Unexpected end of ENDSLEY/BSDIFF43 stream";
    }
    return false;
  };
  BaseReader base(baseFd, baseStat.st_size);

  std::vector<uint8_t> diffBuffer(kBzipChunkSize);
  std::vector<uint8_t> baseBuffer(kBzipChunkSize);
  std::vector<uint8_t> outputBuffer(kBzipChunkSize);
  int64_t outputPos = 0;
  int64_t oldPos = 0;

  while (outputPos < newSize) {
    uint8_t controlBytes[24];
    if (!readPatch(controlBytes, sizeof(controlBytes))) {
      cleanup();
      return 0;
    }

    int64_t addLen = ReadOfft(controlBytes);
    int64_t copyLen = ReadOfft(controlBytes + 8);
    int64_t seekLen = ReadOfft(controlBytes + 16);

    if (addLen < 0 || copyLen < 0) {
      return fail("Negative add/copy length in control block");
    }

    int64_t remainingOutput = newSize - outputPos;

    if (addLen > remainingOutput || copyLen > remainingOutput - addLen) {
      return fail("ENDSLEY/BSDIFF43 stream is truncated");
    }

    size_t remainingAdd = static_cast<size_t>(addLen);
    while (remainingAdd > 0) {
      size_t chunkSize = std::min<size_t>(remainingAdd, kBzipChunkSize);
      if (!readPatch(diffBuffer.data(), chunkSize) ||
          !base.ReadAt(oldPos, baseBuffer.data(), chunkSize, error)) {
        cleanup();
        return 0;
      }

      for (size_t index = 0; index < chunkSize; index += 1) {
        outputBuffer[index] = static_cast<uint8_t>(
            (diffBuffer[index] + baseBuffer[index]) & 0xFF);
      }

      if (!WriteAll(outputFile, outputBuffer.data(), chunkSize, error)) {
        cleanup();
        return 0;
      }

      int64_t nextOldPos = 0;
      if (!CheckedAddInt64(oldPos, static_cast<int64_t>(chunkSize), &nextOldPos)) {
        return fail("Old file seek overflow");
      }
      oldPos = nextOldPos;
      outputPos += static_cast<int64_t>(chunkSize);
      remainingAdd -= chunkSize;
    }

    size_t remainingCopy = static_cast<size_t>(copyLen);
    while (remainingCopy > 0) {
      size_t chunkSize = std::min<size_t>(remainingCopy, kBzipChunkSize);
      if (!readPatch(diffBuffer.data(), chunkSize) ||
          !WriteAll(outputFile, diffBuffer.data(), chunkSize, error)) {
        cleanup();
        return 0;
      }
      outputPos += static_cast<int64_t>(chunkSize);
      remainingCopy -= chunkSize;
    }

    int64_t nextOldPos = 0;
    if (!CheckedAddInt64(oldPos, seekLen, &nextOldPos)) {
      return fail("Old file seek overflow");
    }
    oldPos = nextOldPos;
  }

  if (fclose(outputFile) != 0) {
    outputFile = nullptr;
    return fail("Failed to close patch output file");
  }
  outputFile = nullptr;

  if (rename(tempOutputPath.c_str(),
             outputPath) != 0) {
    return fail("Failed to move patch output file");
  }

  success = true;
  cleanup();
  return 1;
}
