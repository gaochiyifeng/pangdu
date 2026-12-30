using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading;

namespace Pangdu.Link
{
    internal interface IFramePipe : IDisposable
    {
        void SendFrame(byte type, byte[] payload);
        bool ReceiveFrame(out byte type, out byte[] payload);
    }

    internal sealed class StreamFramePipe : IFramePipe
    {
        internal const int MaxPayload = 131072;
        private readonly Stream stream;
        private readonly object writeLock = new object();
        private volatile bool closed;

        internal StreamFramePipe(Stream inner) { stream = inner; }

        public void SendFrame(byte type, byte[] payload)
        {
            if (payload == null) payload = new byte[0];
            if (payload.Length > MaxPayload) throw new InvalidDataException("Frame exceeds limit");
            byte[] header = new byte[5];
            header[0] = type;
            header[1] = (byte)(payload.Length >> 24);
            header[2] = (byte)(payload.Length >> 16);
            header[3] = (byte)(payload.Length >> 8);
            header[4] = (byte)payload.Length;
            lock (writeLock)
            {
                if (closed) throw new IOException("Pipe closed");
                stream.Write(header, 0, 5);
                if (payload.Length > 0) stream.Write(payload, 0, payload.Length);
                stream.Flush();
            }
        }

        private bool ReadExact(byte[] buf, int count)
        {
            int pos = 0;
            while (pos < count)
            {
                int n = stream.Read(buf, pos, count - pos);
                if (n <= 0)
                {
                    if (pos == 0) return false;
                    throw new EndOfStreamException();
                }
                pos += n;
            }
            return true;
        }

        public bool ReceiveFrame(out byte type, out byte[] payload)
        {
            type = 0; payload = null;
            byte[] header = new byte[5];
            if (!ReadExact(header, 5)) return false;
            type = header[0];
            int length = (header[1] << 24) | (header[2] << 16) | (header[3] << 8) | header[4];
            if (length < 0 || length > MaxPayload) throw new InvalidDataException("Invalid frame length");
            payload = new byte[length];
            if (length > 0 && !ReadExact(payload, length)) throw new EndOfStreamException();
            return true;
        }

        public void Dispose()
        {
            closed = true;
            try { stream.Dispose(); } catch { }
        }
    }

    internal sealed class WebSocketFramePipe : IFramePipe
    {
        private readonly PhysicalBypass.IRelayWebSocket ws;
        private readonly object writeLock = new object();
        private volatile bool closed;

        internal WebSocketFramePipe(ClientWebSocket socket) : this(new PhysicalBypass.ManagedRelayWebSocket(socket)) { }
        internal WebSocketFramePipe(PhysicalBypass.IRelayWebSocket socket) { ws = socket; }

        public void SendFrame(byte type, byte[] payload)
        {
            if (payload == null) payload = new byte[0];
            if (payload.Length > StreamFramePipe.MaxPayload) throw new InvalidDataException("Frame exceeds limit");
            byte[] packet = new byte[5 + payload.Length];
            packet[0] = type;
            packet[1] = (byte)(payload.Length >> 24);
            packet[2] = (byte)(payload.Length >> 16);
            packet[3] = (byte)(payload.Length >> 8);
            packet[4] = (byte)payload.Length;
            if (payload.Length > 0) Buffer.BlockCopy(payload, 0, packet, 5, payload.Length);
            lock (writeLock)
            {
                if (closed || !ws.IsOpen) throw new IOException("WebSocket closed");
                ws.SendBinary(packet, CancellationToken.None);
            }
        }

        public bool ReceiveFrame(out byte type, out byte[] payload)
        {
            type = 0; payload = null;
            byte[] all = ws.ReceiveBinary(CancellationToken.None, StreamFramePipe.MaxPayload + 5);
            if (all == null) return false;
            if (all.Length < 5) throw new InvalidDataException("Short WS frame");
            type = all[0];
            int length = (all[1] << 24) | (all[2] << 16) | (all[3] << 8) | all[4];
            if (length != all.Length - 5 || length > StreamFramePipe.MaxPayload)
                throw new InvalidDataException("Mismatched WS frame length");
            payload = new byte[length];
            if (length > 0) Buffer.BlockCopy(all, 5, payload, 0, length);
            return true;
        }

        public void Dispose()
        {
            closed = true;
            try { ws.Dispose(); } catch { }
        }
    }

    internal sealed class TunnelIdentityException : IOException
    {
        internal readonly string ActualFingerprint;
        internal readonly bool Changed;
        internal TunnelIdentityException(string actual, bool changed)
            : base(changed ? "Host fingerprint changed" : "Host fingerprint unknown")
        {
            ActualFingerprint = actual;
            Changed = changed;
        }
    }

    // Standard pangdu-tunnel-v1 E2EE framing: 1-RTT ECDH P-256 + ECDSA P-256 host binding +
    // RFC 5869 HKDF-SHA256 + AES-256-CBC + HMAC-SHA256 (Encrypt-then-MAC) + monotonic seq + logical streams.
    internal sealed class TunnelSession : IDisposable
    {
        internal const byte FrameClientHello = 0x01;
        internal const byte FrameServerHello = 0x02;
        internal const byte FrameEncrypted = 0x03;

        internal const byte InnerData = 0x10;
        internal const byte InnerOpen = 0x11;
        internal const byte InnerClose = 0x12;
        internal const byte InnerResize = 0x13;
        internal const byte InnerPing = 0x15;
        internal const byte InnerPong = 0x16;

        private readonly IFramePipe pipe;
        private readonly byte[] sendEnc, sendMac, recvEnc, recvMac;
        private readonly object sendGate = new object();
        private readonly object streamGate = new object();
        private readonly Dictionary<int, TunnelStream> streams = new Dictionary<int, TunnelStream>();
        private long sendSeq, recvSeq;
        private volatile bool closed;
        internal readonly string HostFingerprint;
        internal volatile string PhoneId;

        internal event Action<int, string, int, int, TunnelStream> StreamOpened;
        internal event Action<int, int, int> StreamResized;

        private TunnelSession(IFramePipe pipe, string fingerprint,
            byte[] sendEnc, byte[] sendMac, byte[] recvEnc, byte[] recvMac)
        {
            this.pipe = pipe;
            HostFingerprint = fingerprint;
            this.sendEnc = sendEnc;
            this.sendMac = sendMac;
            this.recvEnc = recvEnc;
            this.recvMac = recvMac;
        }

        private static byte[] ExportEcdhPoint(ECDiffieHellmanCng ecdh)
        {
            byte[] blob = ecdh.PublicKey.ToByteArray();
            if (blob.Length != 72) throw new CryptographicException("Unexpected ECDH P-256 blob");
            byte[] point = new byte[65];
            point[0] = 0x04;
            Buffer.BlockCopy(blob, 8, point, 1, 64);
            return point;
        }

        private static byte[] DeriveSharedHash(ECDiffieHellmanCng ecdh, byte[] peerPoint65)
        {
            if (peerPoint65 == null || peerPoint65.Length != 65 || peerPoint65[0] != 0x04)
                throw new InvalidDataException("Invalid peer ECDH point");
            byte[] peerBlob = new byte[72];
            peerBlob[0] = 0x45; peerBlob[1] = 0x43; peerBlob[2] = 0x4B; peerBlob[3] = 0x31; // "ECK1"
            peerBlob[4] = 32;
            Buffer.BlockCopy(peerPoint65, 1, peerBlob, 8, 64);
            using (var peerKey = CngKey.Import(peerBlob, CngKeyBlobFormat.EccPublicBlob))
                return ecdh.DeriveKeyMaterial(peerKey); // Hash/SHA256 mode => SHA256(Z)
        }

        private static byte[] BuildTranscript(byte[] cPub, byte[] sPub, string cNonce, string sNonce, byte[] hostPub)
        {
            byte[] prefix = Encoding.ASCII.GetBytes("pangdu-tunnel-v1\n");
            byte[] cn = Encoding.ASCII.GetBytes(cNonce);
            byte[] sn = Encoding.ASCII.GetBytes(sNonce);
            byte[] result = new byte[prefix.Length + 65 + 65 + 32 + 32 + 65];
            int pos = 0;
            Buffer.BlockCopy(prefix, 0, result, pos, prefix.Length); pos += prefix.Length;
            Buffer.BlockCopy(cPub, 0, result, pos, 65); pos += 65;
            Buffer.BlockCopy(sPub, 0, result, pos, 65); pos += 65;
            Buffer.BlockCopy(cn, 0, result, pos, 32); pos += 32;
            Buffer.BlockCopy(sn, 0, result, pos, 32); pos += 32;
            Buffer.BlockCopy(hostPub, 0, result, pos, 65);
            return result;
        }

        private static byte[] HkdfExpand(byte[] prk, string info)
        {
            byte[] infoBytes = Encoding.ASCII.GetBytes(info);
            byte[] input = new byte[infoBytes.Length + 1];
            Buffer.BlockCopy(infoBytes, 0, input, 0, infoBytes.Length);
            input[infoBytes.Length] = 0x01;
            using (var hmac = new HMACSHA256(prk))
                return hmac.ComputeHash(input);
        }

        private static void DeriveKeys(byte[] sharedHash, byte[] transcript,
            out byte[] c2sEnc, out byte[] c2sMac, out byte[] s2cEnc, out byte[] s2cMac)
        {
            byte[] salt;
            using (var sha = SHA256.Create()) salt = sha.ComputeHash(transcript);
            byte[] prk;
            using (var hmac = new HMACSHA256(salt)) prk = hmac.ComputeHash(sharedHash);
            try
            {
                c2sEnc = HkdfExpand(prk, "pangdu-c2s-enc");
                c2sMac = HkdfExpand(prk, "pangdu-c2s-mac");
                s2cEnc = HkdfExpand(prk, "pangdu-s2c-enc");
                s2cMac = HkdfExpand(prk, "pangdu-s2c-mac");
            }
            finally { Array.Clear(prk, 0, prk.Length); }
        }

        internal static TunnelSession AcceptServer(IFramePipe pipe, HostIdentity identity)
        {
            byte type; byte[] raw;
            if (!pipe.ReceiveFrame(out type, out raw) || type != FrameClientHello || raw.Length > 1024)
                throw new InvalidDataException("Expected CLIENT_HELLO");
            var hello = Frames.Parse(Frames.Utf8.GetString(raw));
            if (hello.Number("v") != 1) throw new InvalidDataException("Unsupported tunnel version");
            string cNonce = hello.Text("cNonce");
            if (cNonce.Length != 32) throw new InvalidDataException("Invalid cNonce");
            byte[] cPub = Convert.FromBase64String(hello.Text("cPub"));
            if (cPub.Length != 65 || cPub[0] != 0x04) throw new InvalidDataException("Invalid cPub");

            using (var ecdh = new ECDiffieHellmanCng(256))
            {
                ecdh.KeyDerivationFunction = ECDiffieHellmanKeyDerivationFunction.Hash;
                ecdh.HashAlgorithm = CngAlgorithm.Sha256;
                byte[] sPub = ExportEcdhPoint(ecdh);
                string sNonce = PhoneProof.RandomCode();
                byte[] transcript = BuildTranscript(cPub, sPub, cNonce, sNonce, identity.PublicPoint);
                byte[] sig = identity.Sign(transcript);
                string reply = Frames.Json(new {
                    v = 1,
                    sPub = Convert.ToBase64String(sPub),
                    sNonce = sNonce,
                    hostPub = Convert.ToBase64String(identity.PublicPoint),
                    hostSig = Convert.ToBase64String(sig)
                });
                pipe.SendFrame(FrameServerHello, Frames.Utf8.GetBytes(reply));
                byte[] sharedHash = DeriveSharedHash(ecdh, cPub);
                byte[] c2sEnc, c2sMac, s2cEnc, s2cMac;
                try { DeriveKeys(sharedHash, transcript, out c2sEnc, out c2sMac, out s2cEnc, out s2cMac); }
                finally { Array.Clear(sharedHash, 0, sharedHash.Length); }
                return new TunnelSession(pipe, identity.Fingerprint, s2cEnc, s2cMac, c2sEnc, c2sMac);
            }
        }

        internal static TunnelSession ConnectClient(IFramePipe pipe, string expectedFingerprint)
        {
            return ConnectClientCore(pipe, expectedFingerprint, false);
        }

        internal static TunnelSession ConnectClientUnpinned(IFramePipe pipe)
        {
            return ConnectClientCore(pipe, "", true);
        }

        private static TunnelSession ConnectClientCore(IFramePipe pipe, string expectedFingerprint, bool allowUnpinned)
        {
            using (var ecdh = new ECDiffieHellmanCng(256))
            {
                ecdh.KeyDerivationFunction = ECDiffieHellmanKeyDerivationFunction.Hash;
                ecdh.HashAlgorithm = CngAlgorithm.Sha256;
                byte[] cPub = ExportEcdhPoint(ecdh);
                string cNonce = PhoneProof.RandomCode();
                string hello = Frames.Json(new { v = 1, cPub = Convert.ToBase64String(cPub), cNonce = cNonce });
                pipe.SendFrame(FrameClientHello, Frames.Utf8.GetBytes(hello));

                byte type; byte[] raw;
                if (!pipe.ReceiveFrame(out type, out raw) || type != FrameServerHello || raw.Length > 1024)
                    throw new InvalidDataException("Expected SERVER_HELLO");
                var reply = Frames.Parse(Frames.Utf8.GetString(raw));
                if (reply.Number("v") != 1) throw new InvalidDataException("Unsupported server version");
                string sNonce = reply.Text("sNonce");
                byte[] sPub = Convert.FromBase64String(reply.Text("sPub"));
                byte[] hostPub = Convert.FromBase64String(reply.Text("hostPub"));
                byte[] hostSig = Convert.FromBase64String(reply.Text("hostSig"));
                string actual = HostIdentity.FingerprintFromPoint(hostPub);
                if (!allowUnpinned)
                {
                    if (String.IsNullOrEmpty(expectedFingerprint))
                        throw new TunnelIdentityException(actual, false);
                    if (actual != expectedFingerprint)
                        throw new TunnelIdentityException(actual, true);
                }
                else if (!String.IsNullOrEmpty(expectedFingerprint) && actual != expectedFingerprint)
                {
                    throw new TunnelIdentityException(actual, true);
                }
                byte[] transcript = BuildTranscript(cPub, sPub, cNonce, sNonce, hostPub);
                if (!HostIdentity.Verify(hostPub, transcript, hostSig))
                    throw new CryptographicException("Invalid host signature");
                byte[] sharedHash = DeriveSharedHash(ecdh, sPub);
                byte[] c2sEnc, c2sMac, s2cEnc, s2cMac;
                try { DeriveKeys(sharedHash, transcript, out c2sEnc, out c2sMac, out s2cEnc, out s2cMac); }
                finally { Array.Clear(sharedHash, 0, sharedHash.Length); }
                return new TunnelSession(pipe, actual, c2sEnc, c2sMac, s2cEnc, s2cMac);
            }
        }

        private static bool ConstantTimeEquals(byte[] a, int aOffset, byte[] b, int bOffset, int len)
        {
            int diff = 0;
            for (int i = 0; i < len; i++) diff |= a[aOffset + i] ^ b[bOffset + i];
            return diff == 0;
        }

        private static void WriteInt64BE(byte[] buf, int offset, long value)
        {
            for (int i = 7; i >= 0; i--) { buf[offset + i] = (byte)(value & 0xFF); value >>= 8; }
        }

        private static long ReadInt64BE(byte[] buf, int offset)
        {
            long v = 0;
            for (int i = 0; i < 8; i++) v = (v << 8) | buf[offset + i];
            return v;
        }

        private static void WriteInt32BE(byte[] buf, int offset, int value)
        {
            buf[offset] = (byte)(value >> 24);
            buf[offset + 1] = (byte)(value >> 16);
            buf[offset + 2] = (byte)(value >> 8);
            buf[offset + 3] = (byte)value;
        }

        private static int ReadInt32BE(byte[] buf, int offset)
        {
            return (buf[offset] << 24) | (buf[offset + 1] << 16) | (buf[offset + 2] << 8) | buf[offset + 3];
        }

        internal void SendInner(byte innerType, int streamId, byte[] body, int offset = 0, int count = -1)
        {
            if (body == null) { body = new byte[0]; offset = 0; count = 0; }
            if (count < 0) count = body.Length - offset;
            if (count < 0 || count > 65536) throw new ArgumentOutOfRangeException("count");

            byte[] plain = new byte[5 + count];
            plain[0] = innerType;
            WriteInt32BE(plain, 1, streamId);
            if (count > 0) Buffer.BlockCopy(body, offset, plain, 5, count);

            lock (sendGate)
            {
                if (closed) throw new IOException("Tunnel closed");
                if (sendSeq == Int64.MaxValue) throw new InvalidOperationException("Sequence exhausted");
                long seq = sendSeq++;
                byte[] iv = new byte[16];
                using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(iv);
                byte[] cipher;
                using (var aes = new AesCryptoServiceProvider { KeySize = 256, Mode = CipherMode.CBC, Padding = PaddingMode.PKCS7, Key = sendEnc, IV = iv })
                using (var enc = aes.CreateEncryptor())
                    cipher = enc.TransformFinalBlock(plain, 0, plain.Length);
                byte[] record = new byte[8 + 16 + cipher.Length + 32];
                WriteInt64BE(record, 0, seq);
                Buffer.BlockCopy(iv, 0, record, 8, 16);
                Buffer.BlockCopy(cipher, 0, record, 24, cipher.Length);
                byte[] mac;
                using (var hmac = new HMACSHA256(sendMac))
                    mac = hmac.ComputeHash(record, 0, 24 + cipher.Length);
                Buffer.BlockCopy(mac, 0, record, 24 + cipher.Length, 32);
                pipe.SendFrame(FrameEncrypted, record);
            }
        }

        private bool ReceiveInner(out byte innerType, out int streamId, out byte[] body)
        {
            innerType = 0; streamId = 0; body = null;
            byte frameType; byte[] record;
            if (!pipe.ReceiveFrame(out frameType, out record)) return false;
            if (frameType != FrameEncrypted || record.Length < 8 + 16 + 16 + 32)
                throw new InvalidDataException("Invalid encrypted record");
            int cipherLen = record.Length - 8 - 16 - 32;
            if ((cipherLen & 15) != 0) throw new InvalidDataException("Unaligned ciphertext");
            long seq = ReadInt64BE(record, 0);
            if (seq != recvSeq) throw new CryptographicException("Out-of-order or replayed record");
            byte[] expectedMac;
            using (var hmac = new HMACSHA256(recvMac))
                expectedMac = hmac.ComputeHash(record, 0, 24 + cipherLen);
            if (!ConstantTimeEquals(expectedMac, 0, record, 24 + cipherLen, 32))
                throw new CryptographicException("MAC verification failed");
            recvSeq++;

            byte[] iv = new byte[16];
            Buffer.BlockCopy(record, 8, iv, 0, 16);
            byte[] plain;
            using (var aes = new AesCryptoServiceProvider { KeySize = 256, Mode = CipherMode.CBC, Padding = PaddingMode.PKCS7, Key = recvEnc, IV = iv })
            using (var dec = aes.CreateDecryptor())
                plain = dec.TransformFinalBlock(record, 24, cipherLen);
            if (plain.Length < 5) throw new InvalidDataException("Short inner frame");
            innerType = plain[0];
            streamId = ReadInt32BE(plain, 1);
            body = new byte[plain.Length - 5];
            if (body.Length > 0) Buffer.BlockCopy(plain, 5, body, 0, body.Length);
            return true;
        }

        internal TunnelStream OpenClientStream(int streamId, string channel, int cols = 80, int rows = 24)
        {
            var stream = new TunnelStream(this, streamId);
            lock (streamGate)
            {
                if (closed || streams.ContainsKey(streamId)) throw new InvalidOperationException();
                streams[streamId] = stream;
            }
            string json = Frames.Json(new { channel = channel, cols = cols, rows = rows });
            SendInner(InnerOpen, streamId, Frames.Utf8.GetBytes(json));
            return stream;
        }

        internal void CloseStream(int streamId)
        {
            TunnelStream target = null;
            lock (streamGate)
            {
                if (streams.TryGetValue(streamId, out target)) streams.Remove(streamId);
            }
            if (target != null) target.MarkRemoteClosed();
            try { if (!closed) SendInner(InnerClose, streamId, null); } catch { }
        }

        internal void RunReadLoop()
        {
            try
            {
                byte innerType; int streamId; byte[] body;
                while (!closed && ReceiveInner(out innerType, out streamId, out body))
                {
                    if (innerType == InnerPing) { SendInner(InnerPong, 0, null); continue; }
                    if (innerType == InnerPong) continue;
                    if (innerType == InnerOpen)
                    {
                        if (streamId <= 0 || body.Length > 512) throw new InvalidDataException("Invalid OPEN");
                        var req = Frames.Parse(Frames.Utf8.GetString(body));
                        string channel = req.Text("channel");
                        int cols = req.ContainsKey("cols") ? req.Number("cols") : 80;
                        int rows = req.ContainsKey("rows") ? req.Number("rows") : 24;
                        var stream = new TunnelStream(this, streamId);
                        lock (streamGate)
                        {
                            if (closed || streams.ContainsKey(streamId) || streams.Count >= 16)
                                throw new InvalidDataException("Stream limit exceeded");
                            streams[streamId] = stream;
                        }
                        var handler = StreamOpened;
                        if (handler != null) handler(streamId, channel, cols, rows, stream);
                        else CloseStream(streamId);
                    }
                    else if (innerType == InnerData)
                    {
                        TunnelStream target;
                        lock (streamGate) streams.TryGetValue(streamId, out target);
                        if (target != null) target.Deliver(body);
                    }
                    else if (innerType == InnerClose)
                    {
                        TunnelStream target;
                        lock (streamGate)
                        {
                            if (streams.TryGetValue(streamId, out target)) streams.Remove(streamId);
                        }
                        if (target != null) target.MarkRemoteClosed();
                    }
                    else if (innerType == InnerResize)
                    {
                        if (body.Length <= 256)
                        {
                            var req = Frames.Parse(Frames.Utf8.GetString(body));
                            var handler = StreamResized;
                            if (handler != null) handler(streamId, req.Number("cols"), req.Number("rows"));
                        }
                    }
                }
            }
            catch { }
            finally { Dispose(); }
        }

        public void Dispose()
        {
            if (closed) return;
            closed = true;
            TunnelStream[] active;
            lock (streamGate)
            {
                active = new TunnelStream[streams.Count];
                streams.Values.CopyTo(active, 0);
                streams.Clear();
            }
            foreach (var s in active) s.MarkRemoteClosed();
            pipe.Dispose();
            Array.Clear(sendEnc, 0, sendEnc.Length);
            Array.Clear(sendMac, 0, sendMac.Length);
            Array.Clear(recvEnc, 0, recvEnc.Length);
            Array.Clear(recvMac, 0, recvMac.Length);
        }
    }

    internal sealed class TunnelStream : Stream
    {
        private readonly TunnelSession owner;
        internal readonly int StreamId;
        private readonly BlockingCollection<byte[]> incoming = new BlockingCollection<byte[]>(128);
        private byte[] current;
        private int currentPos;
        private volatile bool closed;

        internal TunnelStream(TunnelSession owner, int streamId)
        {
            this.owner = owner;
            StreamId = streamId;
        }

        internal void Deliver(byte[] chunk)
        {
            if (chunk == null || chunk.Length == 0 || closed) return;
            try { incoming.Add(chunk); }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
        }

        internal void MarkRemoteClosed()
        {
            try { incoming.CompleteAdding(); } catch { }
        }

        public override bool CanRead { get { return true; } }
        public override bool CanSeek { get { return false; } }
        public override bool CanWrite { get { return true; } }
        public override long Length { get { throw new NotSupportedException(); } }
        public override long Position { get { throw new NotSupportedException(); } set { throw new NotSupportedException(); } }
        public override void Flush() { }
        public override long Seek(long offset, SeekOrigin origin) { throw new NotSupportedException(); }
        public override void SetLength(long value) { throw new NotSupportedException(); }

        public override int Read(byte[] buffer, int offset, int count)
        {
            if (count <= 0) return 0;
            while (current == null || currentPos >= current.Length)
            {
                byte[] next;
                if (!incoming.TryTake(out next, Timeout.Infinite)) return 0;
                current = next;
                currentPos = 0;
            }
            int take = Math.Min(count, current.Length - currentPos);
            Buffer.BlockCopy(current, currentPos, buffer, offset, take);
            currentPos += take;
            return take;
        }

        public override void Write(byte[] buffer, int offset, int count)
        {
            if (closed) throw new IOException("Stream closed");
            int pos = offset, left = count;
            while (left > 0)
            {
                int chunk = Math.Min(left, 32768);
                owner.SendInner(TunnelSession.InnerData, StreamId, buffer, pos, chunk);
                pos += chunk;
                left -= chunk;
            }
        }

        protected override void Dispose(bool disposing)
        {
            if (!closed)
            {
                closed = true;
                MarkRemoteClosed();
                owner.CloseStream(StreamId);
            }
            base.Dispose(disposing);
        }
    }
}
