using System;
using System.Collections.Generic;
using System.IO;
using System.IO.Pipes;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using Microsoft.Win32.SafeHandles;

namespace Pangdu.Link
{
    // Keep the selected directory and every ancestor open without delete sharing. Open
    // the final component itself, never the target of a junction or symbolic link.
    internal sealed class TransferFolder : IDisposable
    {
        private const uint OpenReparse = 0x00200000, BackupSemantics = 0x02000000;
        private const uint ReadAccess = 0x80000000, WriteAccess = 0x40000000, DeleteAccess = 0x10000;
        private const uint OpenExisting = 3, CreateNew = 1;
        private const int FileBasicInfo = 0, FileRenameInfo = 3, FileDispositionInfo = 4;
        private readonly List<SafeFileHandle> parents = new List<SafeFileHandle>();
        internal readonly string DirectoryPath, DirectoryId;

        [StructLayout(LayoutKind.Sequential)]
        private struct HandleInfo
        {
            internal uint Attributes;
            internal System.Runtime.InteropServices.ComTypes.FILETIME Creation, Access, Write;
            internal uint Volume, SizeHigh, SizeLow, Links, IndexHigh, IndexLow;
        }
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern SafeFileHandle CreateFile(string path, uint access, FileShare share, IntPtr security,
            uint creation, uint flags, IntPtr template);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetFileInformationByHandle(SafeFileHandle handle, out HandleInfo info);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool GetFileInformationByHandleEx(SafeFileHandle handle, int kind,
            [Out] byte[] data, uint size);
        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern bool SetFileInformationByHandle(SafeFileHandle handle, int kind, byte[] data, uint size);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern uint GetFileAttributes(string path);

        private static string Identify(SafeFileHandle handle, bool directory)
        {
            HandleInfo info;
            if (!GetFileInformationByHandle(handle, out info) ||
                (info.Attributes & (uint)FileAttributes.ReparsePoint) != 0 ||
                ((info.Attributes & (uint)FileAttributes.Directory) != 0) != directory ||
                (!directory && info.Links != 1)) throw new IOException("Unsafe transfer path");
            // FILE_ID_INFO contains the volume serial and 128-bit file ID. Creation
            // timestamps can change on rename when a recent name is reused on NTFS.
            const int fileIdInfo = 18;
            var id = new byte[24];
            if (!GetFileInformationByHandleEx(handle, fileIdInfo, id, (uint)id.Length) || id.Skip(8).All(b => b == 0))
                throw new IOException("File identity unavailable");
            return Convert.ToBase64String(id);
        }
        internal static string Identity(FileStream file) { return Identify(file.SafeFileHandle, false); }
        internal TransferFolder(string directory)
        {
            if (String.IsNullOrWhiteSpace(directory) || !Regex.IsMatch(directory, @"\A[A-Za-z]:\\") ||
                new DriveInfo(Path.GetPathRoot(directory)).DriveType != DriveType.Fixed) throw new IOException();
            DirectoryPath = Path.GetFullPath(directory);
            if (DirectoryPath.Length > 3) DirectoryPath = DirectoryPath.TrimEnd('\\');
            var paths = new Stack<string>();
            for (string path = DirectoryPath; path != null; path = Path.GetDirectoryName(path)) paths.Push(path);
            try
            {
                foreach (var path in paths)
                {
                    var handle = CreateFile(path, 0x80, FileShare.ReadWrite, IntPtr.Zero, OpenExisting,
                        OpenReparse | BackupSemantics, IntPtr.Zero);
                    if (handle.IsInvalid) { handle.Dispose(); throw new IOException("Cannot pin directory"); }
                    parents.Add(handle);
                    DirectoryId = Identify(handle, true);
                }
            }
            catch { Dispose(); throw; }
        }
        public void Dispose()
        {
            for (int i = parents.Count - 1; i >= 0; i--) parents[i].Dispose();
            parents.Clear();
        }
        internal string Child(string name)
        {
            if (String.IsNullOrEmpty(name) || name == "." || name == ".." ||
                name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0) throw new InvalidDataException();
            return Path.Combine(DirectoryPath, name);
        }
        internal void RequireAbsent(string name)
        {
            if (GetFileAttributes(Child(name)) != UInt32.MaxValue || Marshal.GetLastWin32Error() != 2)
                throw new IOException("Destination exists or is inaccessible");
        }
        private FileStream Open(string name, bool source, bool create, bool allowMissing)
        {
            const uint writeThrough = 0x80000000;
            var handle = CreateFile(Child(name), source ? ReadAccess : ReadAccess | WriteAccess | DeleteAccess,
                source ? FileShare.Read : FileShare.None, IntPtr.Zero, create ? CreateNew : OpenExisting,
                OpenReparse | (source ? 0 : writeThrough) | (create ? (uint)FileAttributes.Hidden : 0), IntPtr.Zero);
            if (handle.IsInvalid)
            {
                int error = Marshal.GetLastWin32Error();
                handle.Dispose();
                if (allowMissing && error == 2) return null;
                throw new IOException("Cannot exclusively open transfer file");
            }
            try
            {
                Identify(handle, false);
                return new FileStream(handle, source ? FileAccess.Read : FileAccess.ReadWrite, 65536, false);
            }
            catch { handle.Dispose(); throw; }
        }
        internal FileStream Create(string name) { return Open(name, false, true, false); }
        internal FileStream Existing(string name) { return Open(name, false, false, true); }
        internal FileStream Read(string name) { return Open(name, true, false, false); }

        // FILE_RENAME_INFO with ReplaceIfExists = FALSE. No close/reopen gap between
        // checking the identity and publishing or removing a file we own.
        internal void Rename(FileStream file, string name, Func<bool> publish)
        {
            RequireAbsent(name);
            foreach (var handle in parents) Identify(handle, true);
            Identity(file);
            if (publish != null)
            {
                var normal = new byte[40]; // FILE_BASIC_INFO, unchanged times, FILE_ATTRIBUTE_NORMAL
                normal[32] = (byte)FileAttributes.Normal;
                if (!SetFileInformationByHandle(file.SafeFileHandle, FileBasicInfo, normal, (uint)normal.Length))
                    throw new IOException("Cannot publish transfer file");
            }
            byte[] target = Encoding.Unicode.GetBytes(Child(name));
            int offset = 2 * IntPtr.Size;
            var rename = new byte[offset + 4 + target.Length + 2];
            Buffer.BlockCopy(BitConverter.GetBytes(target.Length), 0, rename, offset, 4);
            Buffer.BlockCopy(target, 0, rename, offset + 4, target.Length);
            try
            {
                if (publish != null && !publish()) throw new OperationCanceledException();
                if (!SetFileInformationByHandle(file.SafeFileHandle, FileRenameInfo, rename, (uint)rename.Length))
                    throw new IOException("Transfer destination unavailable");
            }
            catch
            {
                if (publish != null)
                {
                    var hidden = new byte[40];
                    hidden[32] = (byte)FileAttributes.Hidden;
                    SetFileInformationByHandle(file.SafeFileHandle, FileBasicInfo, hidden, (uint)hidden.Length);
                }
                throw;
            }
        }

        internal static bool Discard(FileStream file, string expected)
        {
            try
            {
                return file != null && Identity(file) == expected &&
                    SetFileInformationByHandle(file.SafeFileHandle, FileDispositionInfo, new byte[] { 1 }, 1);
            }
            catch (IOException) { return false; }
        }
    }

    internal sealed class TransferOffer
    {
        internal const int Limit = 16 * 1024 * 1024;
        internal readonly string Name;
        internal readonly int Size;

        internal TransferOffer(string name, long size)
        {
            if (size < 0 || size > Limit || String.IsNullOrEmpty(name) || name.Length > 120 ||
                name != name.Trim() || name[0] == '.' || name.EndsWith(".") ||
                name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0 ||
                Regex.IsMatch(name, @"[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]") ||
                Regex.IsMatch(name.Split('.')[0].Trim(), @"\A(?:CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³])\z",
                    RegexOptions.IgnoreCase | RegexOptions.CultureInvariant))
                throw new InvalidDataException();
            Frames.Utf8.GetByteCount(name);
            Name = name;
            Size = (int)size;
        }
        internal static TransferOffer Parse(string line)
        {
            var data = Frames.Parse(line);
            if (data.Count != 2) throw new InvalidDataException();
            return new TransferOffer(data.Text("name"), data.Number("size"));
        }

        // A user-selected local directory. Neither side can ask for paths or a listing.
        internal static void LocalOnly(string path)
        {
            if (String.IsNullOrWhiteSpace(path) || !Regex.IsMatch(path, @"\A[A-Za-z]:\\")) throw new IOException();
            string full = Path.GetFullPath(path);
            string parent = Path.GetDirectoryName(full);
            using (var folder = new TransferFolder(parent ?? full))
                if (parent != null && (File.GetAttributes(full) & FileAttributes.ReparsePoint) != 0) throw new IOException();
        }

        internal void Receive(Stream channel, string directory, Action<int> progress, Func<bool> active)
        {
            LocalOnly(directory);
            string path = Path.Combine(directory, Name);
            if (File.Exists(path) || Directory.Exists(path) || !active()) throw new IOException();
            PhoneProof.Write(channel, "ACCEPT");
            var bytes = new byte[Size];
            int pos = 0;
            while (pos < Size)
            {
                if (!active()) throw new OperationCanceledException();
                int count = channel.Read(bytes, pos, Math.Min(32768, Size - pos));
                if (count <= 0) throw new EndOfStreamException();
                pos += count;
                progress(pos * 100 / Size);
            }
            string hash = PhoneProof.Hash(bytes);
            if (PhoneProof.Read(channel, 64) != hash || !active()) throw new InvalidDataException();
            try
            {
                using (var folder = new TransferFolder(directory))
                using (var file = folder.Create(".pangdu-" + Guid.NewGuid().ToString("N") + ".part"))
                {
                    string identity = TransferFolder.Identity(file);
                    try
                    {
                        file.Write(bytes, 0, Size);
                        file.Flush(true);
                        if (!active()) throw new OperationCanceledException();
                        folder.Rename(file, Name, active);
                    }
                    catch { TransferFolder.Discard(file, identity); throw; }
                }
            }
            finally { Array.Clear(bytes, 0, bytes.Length); }
            PhoneProof.Write(channel, "SAVED " + hash);
            progress(100);
        }

        internal void Send(Stream channel, string source, Action<int> progress, Func<bool> active)
        {
            LocalOnly(source);
            if (!active() || Path.GetFileName(source) != Name) throw new InvalidDataException();
            PhoneProof.Write(channel, Frames.Json(new { name = Name, size = Size }));
            if (PhoneProof.Read(channel, 6) != "ACCEPT" || !active()) throw new IOException();
            var bytes = new byte[Size];
            try
            {
                LocalOnly(source);
                using (var folder = new TransferFolder(Path.GetDirectoryName(source)))
                using (var file = folder.Read(Path.GetFileName(source)))
                {
                    if (file.Length != Size) throw new IOException();
                    int pos = 0;
                    while (pos < Size)
                    {
                        if (!active()) throw new OperationCanceledException();
                        int count = file.Read(bytes, pos, Math.Min(32768, Size - pos));
                        if (count <= 0) throw new EndOfStreamException();
                        channel.Write(bytes, pos, count);
                        pos += count;
                        progress(pos * 100 / Size);
                    }
                }
                if (!active()) throw new OperationCanceledException();
                string hash = PhoneProof.Hash(bytes);
                PhoneProof.Write(channel, hash);
                if (PhoneProof.Read(channel, 70) != "SAVED " + hash) throw new InvalidDataException();
                progress(100);
            }
            finally { Array.Clear(bytes, 0, bytes.Length); }
        }
    }

    // Version 2 is opt-in after the existing paired-phone proof. File payloads are
    // streamed in bounded chunks; no transfer-sized byte arrays are allocated.
    internal sealed class TransferV2Offer
    {
        internal const long Limit = 8L * 1024 * 1024 * 1024;
        internal readonly string Name, Sha256;
        internal readonly long Size;

        internal TransferV2Offer(string name, long size, string sha256)
        {
            // Reuse the filename checks while allowing the v2 size limit.
            new TransferOffer(name, 0);
            if (size < 0 || size > Limit || sha256 == null || !Regex.IsMatch(sha256, @"\A[0-9a-f]{64}\z"))
                throw new InvalidDataException();
            Name = name; Size = size; Sha256 = sha256;
        }

        internal static TransferV2Offer Parse(string line)
        {
            if (String.IsNullOrEmpty(line) || Frames.Utf8.GetByteCount(line) > 4096) throw new InvalidDataException();
            var data = Frames.Parse(line);
            object rawSize = data.Get("size");
            long size;
            if (data.Count != 4 || data.Number("v") != 2 || !(rawSize is int || rawSize is long) ||
                !Int64.TryParse(Convert.ToString(rawSize, System.Globalization.CultureInfo.InvariantCulture), out size))
                throw new InvalidDataException();
            return new TransferV2Offer(data.Text("name"), size, data.Text("sha256"));
        }

        internal string Json()
        {
            return Frames.Json(new { v = 2, name = Name, size = Size, sha256 = Sha256 });
        }
    }

    internal static class TransferV2
    {
        private const int Block = 65536;
        private static string Key(TransferV2Offer offer, TransferFolder folder, string phoneId)
        {
            if (phoneId == null || !Regex.IsMatch(phoneId, @"\A[a-f0-9]{64}\z")) throw new InvalidDataException();
            using (var user = WindowsIdentity.GetCurrent())
                return PhoneProof.Hash(Frames.Utf8.GetBytes(Frames.Json(new {
                    v = 1, account = user.User.Value, phone = phoneId, directory = folder.DirectoryPath.ToUpperInvariant(),
                    folder.DirectoryId, offer.Name, offer.Size, offer.Sha256
                })));
        }

        // One protected, immutable ownership record per accepted offer. No directory scan,
        // path from disk or user-profile database. Keep both handles exclusive during use.
        private sealed class Checkpoint : IDisposable
        {
            private readonly string key, recordName;
            private readonly TransferFolder folder;
            private FileStream record;
            private string recordId, partId;
            internal FileStream Part { get; private set; }
            private static string PartName(string token) { return ".pangdu-transfer-" + token + ".part"; }
            private byte[] Purpose { get { return Frames.Utf8.GetBytes("Pangdu.FileTransfer.v2\n" + key); } }

            internal Checkpoint(TransferFolder directory, TransferV2Offer offer, string phone)
            {
                folder = directory;
                key = Key(offer, folder, phone);
                recordName = ".pangdu-" + key + ".resume";
                try
                {
                    record = folder.Existing(recordName);
                    if (record != null) Restore(offer);
                    if (Part == null) Create();
                }
                catch { Dispose(); throw; }
            }

            private void Restore(TransferV2Offer offer)
            {
                recordId = TransferFolder.Identity(record);
                if (record.Length <= 0 || record.Length > 4096) throw new InvalidDataException("Unknown transfer record");
                var sealedRecord = new byte[(int)record.Length];
                for (int pos = 0; pos < sealedRecord.Length;)
                {
                    int read = record.Read(sealedRecord, pos, sealedRecord.Length - pos);
                    if (read == 0) throw new EndOfStreamException();
                    pos += read;
                }
                string[] data;
                try
                {
                    byte[] plain = ProtectedData.Unprotect(sealedRecord, Purpose, DataProtectionScope.CurrentUser);
                    try { data = Frames.Utf8.GetString(plain).Split('\n'); }
                    finally { Array.Clear(plain, 0, plain.Length); }
                }
                catch (CryptographicException) { throw new InvalidDataException("Unknown transfer record"); }
                if (data.Length != 4 || data[0] != key || data[1] != recordId ||
                    !Regex.IsMatch(data[2], @"\A[a-f0-9]{32}\z")) throw new InvalidDataException("Unverified transfer record");
                partId = data[3];
                Part = folder.Existing(PartName(data[2]));
                if (Part == null)
                {
                    // A previous commit may have completed just before process exit.
                    // Only retire the authenticated record itself, by its current handle.
                    if (!TransferFolder.Discard(record, recordId)) throw new IOException("Stale transfer record");
                    record.Dispose();
                    record = null;
                    return;
                }
                if (TransferFolder.Identity(Part) != partId || Part.Length > offer.Size)
                    throw new IOException("Partial identity or size changed");
            }

            private void Create()
            {
                string token = Guid.NewGuid().ToString("N");
                try
                {
                    Part = folder.Create(PartName(token));
                    partId = TransferFolder.Identity(Part);
                    record = folder.Create(".pangdu-" + Guid.NewGuid().ToString("N") + ".tmp");
                    recordId = TransferFolder.Identity(record);
                    byte[] plain = Frames.Utf8.GetBytes(key + "\n" + recordId + "\n" + token + "\n" + partId);
                    byte[] encoded;
                    try { encoded = ProtectedData.Protect(plain, Purpose, DataProtectionScope.CurrentUser); }
                    finally { Array.Clear(plain, 0, plain.Length); }
                    record.Write(encoded, 0, encoded.Length);
                    record.Flush(true);
                    folder.Rename(record, recordName, null);
                }
                catch
                {
                    TransferFolder.Discard(record, recordId);
                    TransferFolder.Discard(Part, partId);
                    throw;
                }
            }

            internal void Commit(string name, Func<bool> active)
            {
                if (TransferFolder.Identity(Part) != partId || TransferFolder.Identity(record) != recordId)
                    throw new IOException("Transfer identity changed");
                if (!active()) throw new OperationCanceledException();
                folder.Rename(Part, name, active);
                TransferFolder.Discard(record, recordId);
            }

            internal void DiscardCorrupt()
            {
                if (TransferFolder.Discard(Part, partId)) TransferFolder.Discard(record, recordId);
            }

            public void Dispose()
            {
                try { if (Part != null) Part.Dispose(); }
                finally { if (record != null) record.Dispose(); }
            }
        }

        private static string Hex(byte[] bytes) { return BitConverter.ToString(bytes).Replace("-", "").ToLowerInvariant(); }
        private static string Digest(IncrementalHash hash) { return Hex(hash.GetHashAndReset()); }

        private static string PrefixHash(FileStream file, long count, IncrementalHash complete, Func<bool> active)
        {
            file.Position = 0;
            using (var prefix = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            {
                var bytes = new byte[Block]; long readTotal = 0;
                try
                {
                    while (readTotal < count)
                    {
                        if (!active()) throw new OperationCanceledException();
                        int read = file.Read(bytes, 0, (int)Math.Min(bytes.Length, count - readTotal));
                        if (read <= 0) throw new EndOfStreamException();
                        prefix.AppendData(bytes, 0, read);
                        if (complete != null) complete.AppendData(bytes, 0, read);
                        readTotal += read;
                    }
                    return Digest(prefix);
                }
                finally { Array.Clear(bytes, 0, bytes.Length); }
            }
        }

        private static void CheckFreeSpace(string directory, long needed)
        {
            TransferOffer.LocalOnly(directory);
            var drive = new DriveInfo(Path.GetPathRoot(Path.GetFullPath(directory)));
            if (!drive.IsReady || drive.AvailableFreeSpace < needed) throw new IOException("Insufficient space");
        }

        private static string HashFile(FileStream file, Action<int> progress, Func<bool> active)
        {
            long size = file.Length;
            if (size < 0 || size > TransferV2Offer.Limit) throw new InvalidDataException();
            using (var hash = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            {
                var bytes = new byte[Block]; long total = 0;
                try
                {
                    while (true)
                    {
                        if (!active()) throw new OperationCanceledException();
                        int read = file.Read(bytes, 0, bytes.Length);
                        if (read == 0) break;
                        hash.AppendData(bytes, 0, read); total += read;
                        progress(size == 0 ? 0 : (int)Math.Min(49, total * 50 / size));
                    }
                }
                finally { Array.Clear(bytes, 0, bytes.Length); }
                if (total != size || file.Length != size) throw new IOException("Source changed");
                return Digest(hash);
            }
        }

        internal static void Send(Stream channel, string source, Action<int> progress, Func<bool> active)
        {
            TransferOffer.LocalOnly(source);
            string hash;
            // Hash and transmit through the same handle, including while waiting for OFFSET.
            using (var folder = new TransferFolder(Path.GetDirectoryName(source)))
            using (var file = folder.Read(Path.GetFileName(source)))
            using (var hashState = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            {
                long size = file.Length;
                hash = HashFile(file, progress, active);
                if (!active()) throw new OperationCanceledException();
                var offer = new TransferV2Offer(Path.GetFileName(source), size, hash);
                PhoneProof.Write(channel, offer.Json());
                string offsetLine = PhoneProof.Read(channel, 160);
                var match = Regex.Match(offsetLine, @"\AOFFSET (0|[1-9][0-9]*) ([0-9a-f]{64})\z");
                long offset;
                if (!match.Success || !Int64.TryParse(match.Groups[1].Value, out offset) || offset > size) throw new InvalidDataException();
                if (!active()) throw new OperationCanceledException();
                TransferFolder.Identity(file);
                string actualPrefix = PrefixHash(file, offset, hashState, active);
                if (!active()) throw new OperationCanceledException();
                bool resume = String.Equals(actualPrefix, match.Groups[2].Value, StringComparison.Ordinal);
                if (!resume) { PhoneProof.Write(channel, "RESET"); file.Position = 0; hashState.GetHashAndReset(); offset = 0; }
                else PhoneProof.Write(channel, "DATA");
                file.Position = offset;
                var bytes = new byte[Block]; long sent = offset;
                while (sent < size)
                {
                    if (!active()) throw new OperationCanceledException();
                    int read = file.Read(bytes, 0, (int)Math.Min(bytes.Length, size - sent));
                    if (read <= 0) throw new EndOfStreamException();
                    hashState.AppendData(bytes, 0, read);
                    if (!active()) throw new OperationCanceledException();
                    channel.Write(bytes, 0, read); channel.Flush();
                    sent += read; progress(size == 0 ? 99 : (int)Math.Min(99, 50 + sent * 49 / size));
                }
                Array.Clear(bytes, 0, bytes.Length);
                if (!active() || file.Length != size || Digest(hashState) != hash) throw new IOException("Source changed during transfer");
            }
            if (PhoneProof.Read(channel, 80) != "SAVED " + hash || !active()) throw new InvalidDataException();
            progress(100);
        }

        internal static void Receive(Stream channel, TransferV2Offer offer, string directory, string phoneId,
            Action<int> progress, Func<bool> active)
        {
            if (!active()) throw new OperationCanceledException();
            using (var folder = new TransferFolder(directory))
            {
                folder.RequireAbsent(offer.Name);
                if (!active()) throw new OperationCanceledException();
                ReceiveApproved(channel, offer, folder, phoneId, progress, active);
            }
            if (!active()) throw new OperationCanceledException();
            PhoneProof.Write(channel, "SAVED " + offer.Sha256);
            progress(100);
        }

        private static void ReceiveApproved(Stream channel, TransferV2Offer offer, TransferFolder folder, string phoneId,
            Action<int> progress, Func<bool> active)
        {
            using (var checkpoint = new Checkpoint(folder, offer, phoneId))
            using (var hashState = IncrementalHash.CreateHash(HashAlgorithmName.SHA256))
            {
                var file = checkpoint.Part;
                long offset = file.Length;
                CheckFreeSpace(folder.DirectoryPath, offer.Size - offset);
                string prefix = PrefixHash(file, offset, hashState, active);
                progress(offer.Size == 0 ? 0 : (int)Math.Min(99, offset * 99 / offer.Size));
                folder.RequireAbsent(offer.Name);
                if (!active()) throw new OperationCanceledException();
                PhoneProof.Write(channel, "OFFSET " + offset.ToString(System.Globalization.CultureInfo.InvariantCulture) + " " + prefix);
                string mode = PhoneProof.Read(channel, 16);
                if (!active()) throw new OperationCanceledException();
                if (mode == "RESET")
                {
                    CheckFreeSpace(folder.DirectoryPath, offer.Size - offset);
                    file.SetLength(0); file.Flush(true); hashState.GetHashAndReset(); offset = 0;
                    CheckFreeSpace(folder.DirectoryPath, offer.Size);
                }
                else if (mode != "DATA") throw new InvalidDataException();
                file.Position = offset;
                var bytes = new byte[Block]; long received = offset;
                try
                {
                    while (received < offer.Size)
                    {
                        if (!active()) throw new OperationCanceledException();
                        int read = channel.Read(bytes, 0, (int)Math.Min(bytes.Length, offer.Size - received));
                        if (read <= 0) throw new EndOfStreamException();
                        if (!active()) throw new OperationCanceledException();
                        hashState.AppendData(bytes, 0, read);
                        file.Write(bytes, 0, read); received += read;
                        if ((received & 0xfffff) < read) file.Flush(true);
                        progress(offer.Size == 0 ? 99 : (int)Math.Min(99, received * 99 / offer.Size));
                    }
                    file.Flush(true);
                }
                finally
                {
                    try { file.Flush(true); } catch (Exception) { }
                    Array.Clear(bytes, 0, bytes.Length);
                }
                if (!active()) throw new OperationCanceledException();
                if (Digest(hashState) != offer.Sha256)
                {
                    checkpoint.DiscardCorrupt();
                    throw new InvalidDataException("Full file hash mismatch");
                }
                checkpoint.Commit(offer.Name, active);
            }
        }
    }

    internal static class TransferPipe
    {
        private static string Name { get { return "Pangdu.Files.1." + WindowsIdentity.GetCurrent().User.Value; } }
        internal static NamedPipeServerStream Open()
        {
            var security = new PipeSecurity();
            security.SetAccessRuleProtection(true, false);
            security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.NetworkSid, null),
                PipeAccessRights.FullControl, AccessControlType.Deny));
            security.AddAccessRule(new PipeAccessRule(WindowsIdentity.GetCurrent().User,
                PipeAccessRights.FullControl, AccessControlType.Allow));
            return new NamedPipeServerStream(Name, PipeDirection.InOut, 1, PipeTransmissionMode.Byte,
                PipeOptions.Asynchronous, 65536, 65536, security);
        }
        internal static int Forward()
        {
            return Forward(Console.OpenStandardInput(), Console.OpenStandardOutput());
        }

        internal static int Forward(Stream input, Stream output)
        {
            try
            {
                using (var pipe = new NamedPipeClientStream(".", Name, PipeDirection.InOut, PipeOptions.Asynchronous,
                    TokenImpersonationLevel.Identification))
                {
                    pipe.Connect(1800);
                    const int totalTimeout = 7200000;
                    using (var deadline = new Timer(_ => pipe.Dispose(), null, totalTimeout, Timeout.Infinite))
                    {
                    new Thread(delegate() {
                        try { CopyWithTimeout(input, pipe); }
                        catch (Exception) { }
                        finally { pipe.Dispose(); }
                    }) { IsBackground = true }.Start();
                    CopyWithTimeout(pipe, output);
                    return 0;
                    }
                }
            }
            catch (Exception) { return 1; }
        }

        private static void CopyWithTimeout(Stream input, Stream output)
        {
            var buffer = new byte[65536];
            while (true)
            {
                int read = input.Read(buffer, 0, buffer.Length);
                if (read == 0) return;
                output.Write(buffer, 0, read);
                output.Flush();
            }
        }
    }
}
