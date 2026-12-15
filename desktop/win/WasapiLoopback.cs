using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;

namespace SoundBeam.WinAudio
{
    internal static class WasapiLoopback
    {
        private const int CLSCTX_ALL = 23;
        private const int eRender = 0;
        private const int eConsole = 0;
        private const int AUDCLNT_SHAREMODE_SHARED = 0;
        private const int AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000;
        private const int AUDCLNT_BUFFERFLAGS_SILENT = 0x2;
        private const int WAVE_FORMAT_PCM = 1;
        private const int WAVE_FORMAT_IEEE_FLOAT = 3;
        private const int WAVE_FORMAT_EXTENSIBLE = 0xFFFE;
        private const int TARGET_RATE = 48000;

        private static readonly Guid KSDATAFORMAT_SUBTYPE_IEEE_FLOAT =
            new Guid("00000003-0000-0010-8000-00aa00389b71");
        private static readonly Guid KSDATAFORMAT_SUBTYPE_PCM =
            new Guid("00000001-0000-0010-8000-00aa00389b71");

        [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
        private class MMDeviceEnumeratorCom { }

        [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDeviceEnumerator
        {
            int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IntPtr ppDevices);
            int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
        }

        [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDevice
        {
            int Activate(ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
        }

        [ComImport, Guid("1CB9AD4C-DBFA-4c32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioClient
        {
            int Initialize(int ShareMode, int StreamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, IntPtr AudioSessionGuid);
            int GetBufferSize(out uint pNumBufferFrames);
            int GetStreamLatency(out long phnsLatency);
            int GetCurrentPadding(out uint pNumPaddingFrames);
            int IsFormatSupported(int ShareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
            int GetMixFormat(out IntPtr ppDeviceFormat);
            int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
            int Start();
            int Stop();
            int Reset();
            int SetEventHandle(IntPtr eventHandle);
            int GetService(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
        }

        [ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioCaptureClient
        {
            int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out uint pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
            int ReleaseBuffer(uint NumFramesRead);
            int GetNextPacketSize(out uint pNumFramesInNextPacket);
        }

        [StructLayout(LayoutKind.Sequential, Pack = 1)]
        private struct WAVEFORMATEX
        {
            public ushort wFormatTag;
            public ushort nChannels;
            public uint nSamplesPerSec;
            public uint nAvgBytesPerSec;
            public ushort nBlockAlign;
            public ushort wBitsPerSample;
            public ushort cbSize;
        }

        [StructLayout(LayoutKind.Sequential, Pack = 1)]
        private struct WAVEFORMATEXTENSIBLE
        {
            public WAVEFORMATEX Format;
            public ushort wValidBitsPerSample;
            public uint dwChannelMask;
            public Guid SubFormat;
        }

        private static int Main()
        {
            try
            {
                var enumerator = (IMMDeviceEnumerator)new MMDeviceEnumeratorCom();
                IMMDevice device;
                Marshal.ThrowExceptionForHR(enumerator.GetDefaultAudioEndpoint(eRender, eConsole, out device));

                var iidAudioClient = typeof(IAudioClient).GUID;
                object audioClientObj;
                Marshal.ThrowExceptionForHR(device.Activate(ref iidAudioClient, CLSCTX_ALL, IntPtr.Zero, out audioClientObj));
                var audioClient = (IAudioClient)audioClientObj;

                IntPtr fmtPtr;
                Marshal.ThrowExceptionForHR(audioClient.GetMixFormat(out fmtPtr));

                WAVEFORMATEX wfx = (WAVEFORMATEX)Marshal.PtrToStructure(fmtPtr, typeof(WAVEFORMATEX));
                bool isFloat = wfx.wFormatTag == WAVE_FORMAT_IEEE_FLOAT;
                if (wfx.wFormatTag == WAVE_FORMAT_EXTENSIBLE && wfx.cbSize >= 22)
                {
                    var ext = (WAVEFORMATEXTENSIBLE)Marshal.PtrToStructure(fmtPtr, typeof(WAVEFORMATEXTENSIBLE));
                    isFloat = ext.SubFormat == KSDATAFORMAT_SUBTYPE_IEEE_FLOAT;
                }

                int srcRate = (int)wfx.nSamplesPerSec;
                int srcChannels = wfx.nChannels;
                int srcBits = wfx.wBitsPerSample;
                int blockAlign = wfx.nBlockAlign;

                // 20 ms loopback buffer
                long bufferDuration = 200000;
                Marshal.ThrowExceptionForHR(audioClient.Initialize(
                    AUDCLNT_SHAREMODE_SHARED,
                    AUDCLNT_STREAMFLAGS_LOOPBACK,
                    bufferDuration,
                    0,
                    fmtPtr,
                    IntPtr.Zero));
                Marshal.FreeCoTaskMem(fmtPtr);

                var iidCapture = typeof(IAudioCaptureClient).GUID;
                object captureObj;
                Marshal.ThrowExceptionForHR(audioClient.GetService(ref iidCapture, out captureObj));
                var capture = (IAudioCaptureClient)captureObj;

                Marshal.ThrowExceptionForHR(audioClient.Start());
                Console.Error.WriteLine(
                    string.Format("WASAPI loopback started ({0} Hz, {1} ch, {2}-bit {3})",
                    srcRate, srcChannels, srcBits, isFloat ? "float" : "pcm"));

                Stream stdout = Console.OpenStandardOutput();
                byte[] scratch = new byte[65536];
                byte[] outBuf = new byte[65536];
                double resamplePos = 0.0;
                float prevL = 0f, prevR = 0f;

                while (true)
                {
                    uint packetFrames;
                    int hr = capture.GetNextPacketSize(out packetFrames);
                    if (hr < 0) Marshal.ThrowExceptionForHR(hr);

                    if (packetFrames == 0)
                    {
                        Thread.Sleep(5);
                        continue;
                    }

                    while (packetFrames > 0)
                    {
                        IntPtr dataPtr;
                        uint numFrames;
                        uint flags;
                        ulong devPos, qpcPos;
                        hr = capture.GetBuffer(out dataPtr, out numFrames, out flags, out devPos, out qpcPos);
                        if (hr < 0) Marshal.ThrowExceptionForHR(hr);

                        int frames = (int)numFrames;
                        if (frames > 0)
                        {
                            int neededBytes = frames * blockAlign;
                            if (scratch.Length < neededBytes) scratch = new byte[neededBytes];
                            if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0)
                            {
                                Array.Clear(scratch, 0, neededBytes);
                            }
                            else
                            {
                                Marshal.Copy(dataPtr, scratch, 0, neededBytes);
                            }

                            int outBytes = ConvertAndResample(
                                scratch, frames, srcRate, srcChannels, srcBits, blockAlign, isFloat,
                                ref prevL, ref prevR, ref resamplePos, ref outBuf);
                            if (outBytes > 0)
                            {
                                stdout.Write(outBuf, 0, outBytes);
                                stdout.Flush();
                            }
                        }

                        Marshal.ThrowExceptionForHR(capture.ReleaseBuffer(numFrames));
                        hr = capture.GetNextPacketSize(out packetFrames);
                        if (hr < 0) Marshal.ThrowExceptionForHR(hr);
                    }
                }
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("WASAPI loopback error: " + ex.Message);
                return 1;
            }
        }

        private static float ReadSample(byte[] buf, int offset, int bits, bool isFloat)
        {
            if (isFloat && bits == 32)
            {
                return BitConverter.ToSingle(buf, offset);
            }
            if (!isFloat && bits == 16)
            {
                return BitConverter.ToInt16(buf, offset) / 32768f;
            }
            if (!isFloat && bits == 32)
            {
                return BitConverter.ToInt32(buf, offset) / 2147483648f;
            }
            if (!isFloat && bits == 24)
            {
                int val = buf[offset] | (buf[offset + 1] << 8) | ((sbyte)buf[offset + 2] << 16);
                return val / 8388608f;
            }
            return 0f;
        }

        private static int ConvertAndResample(
            byte[] src,
            int frames,
            int srcRate,
            int srcChannels,
            int srcBits,
            int blockAlign,
            bool isFloat,
            ref float prevL,
            ref float prevR,
            ref double pos,
            ref byte[] outBuf)
        {
            int bytesPerSample = srcBits / 8;
            if (srcRate == TARGET_RATE)
            {
                int outLen = frames * 4;
                if (outBuf.Length < outLen) outBuf = new byte[outLen];
                for (int i = 0; i < frames; i++)
                {
                    int baseOff = i * blockAlign;
                    float l = ReadSample(src, baseOff, srcBits, isFloat);
                    float r = srcChannels >= 2
                        ? ReadSample(src, baseOff + bytesPerSample, srcBits, isFloat)
                        : l;
                    WriteS16Stereo(outBuf, i * 4, l, r);
                }
                return outLen;
            }

            double step = (double)srcRate / TARGET_RATE;
            int estFrames = (int)Math.Ceiling(frames / step) + 4;
            if (outBuf.Length < estFrames * 4) outBuf = new byte[estFrames * 4];
            int written = 0;

            while (pos < frames)
            {
                int idx0 = (int)Math.Floor(pos);
                double frac = pos - idx0;

                float l0, r0, l1, r1;
                if (idx0 < 0)
                {
                    l0 = prevL; r0 = prevR;
                }
                else
                {
                    int o0 = idx0 * blockAlign;
                    l0 = ReadSample(src, o0, srcBits, isFloat);
                    r0 = srcChannels >= 2 ? ReadSample(src, o0 + bytesPerSample, srcBits, isFloat) : l0;
                }

                int idx1 = Math.Min(frames - 1, idx0 + 1);
                int o1 = idx1 * blockAlign;
                l1 = ReadSample(src, o1, srcBits, isFloat);
                r1 = srcChannels >= 2 ? ReadSample(src, o1 + bytesPerSample, srcBits, isFloat) : l1;

                float l = (float)(l0 + (l1 - l0) * frac);
                float r = (float)(r0 + (r1 - r0) * frac);
                WriteS16Stereo(outBuf, written * 4, l, r);
                written++;
                pos += step;
            }

            pos -= frames;
            int lastOff = (frames - 1) * blockAlign;
            prevL = ReadSample(src, lastOff, srcBits, isFloat);
            prevR = srcChannels >= 2 ? ReadSample(src, lastOff + bytesPerSample, srcBits, isFloat) : prevL;
            return written * 4;
        }

        private static void WriteS16Stereo(byte[] dst, int offset, float l, float r)
        {
            if (l > 1f) l = 1f; else if (l < -1f) l = -1f;
            if (r > 1f) r = 1f; else if (r < -1f) r = -1f;
            short sl = (short)Math.Round(l * 32767f);
            short sr = (short)Math.Round(r * 32767f);
            dst[offset] = (byte)(sl & 0xFF);
            dst[offset + 1] = (byte)((sl >> 8) & 0xFF);
            dst[offset + 2] = (byte)(sr & 0xFF);
            dst[offset + 3] = (byte)((sr >> 8) & 0xFF);
        }
    }
}
