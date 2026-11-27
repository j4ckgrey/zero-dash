// zero_dash: tell every decoder that our H.264 stream never reorders frames.
//
// Hardware decoders (measured: Rockchip OMX on the RK3326 head unit, 108 ms per frame) hold
// frames back in case a later one must be shown first, unless the stream's SPS says it never
// does: VUI bitstream_restriction with max_num_reorder_frames = 0 and max_dec_frame_buffering =
// max_num_ref_frames. MediaCodec encoders on phones leave that out. This rewrites the SPS in a
// config packet (Annex B: SPS + PPS): every field copied bit for bit, the VUI's
// bitstream_restriction added or replaced. Anything it cannot parse is passed through unchanged.
import java.io.ByteArrayOutputStream;

final class SpsFix {
    private SpsFix() { }

    /** The config packet with its SPS rewritten (or unchanged, if there is nothing to do or parse). */
    static byte[] fix(byte[] annexB) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(annexB.length + 16);
            int i = 0;
            while (i < annexB.length) {
                int start = nextStart(annexB, i);
                if (start < 0) break;
                int sc = annexB[start + 2] == 1 ? 3 : 4;      // 00 00 01 or 00 00 00 01
                int nal = start + sc, end = nextStart(annexB, nal);
                if (end < 0) end = annexB.length;
                out.write(annexB, start, sc);
                if ((annexB[nal] & 0x1f) == 7) out.write(fixSps(annexB, nal, end));
                else out.write(annexB, nal, end - nal);
                i = end;
            }
            return out.size() > 0 ? out.toByteArray() : annexB;
        } catch (Exception e) {
            return annexB;
        }
    }

    private static int nextStart(byte[] b, int from) {
        for (int i = from; i + 3 <= b.length; i++) {
            if (b[i] == 0 && b[i + 1] == 0 && (b[i + 2] == 1 || i + 3 < b.length && b[i + 2] == 0 && b[i + 3] == 1)) return i;
        }
        return -1;
    }

    // ---- one SPS NAL (header byte + RBSP with emulation prevention) ------------------------------

    private static byte[] fixSps(byte[] b, int from, int to) {
        byte[] rbsp = unescape(b, from + 1, to);
        Bits in = new Bits(rbsp);
        Writer w = new Writer();
        int profile = in.copy(w, 8);
        in.copy(w, 8);                                        // constraint flags
        in.copy(w, 8);                                        // level
        in.copyUe(w);                                         // seq_parameter_set_id
        if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44 || profile == 83
                || profile == 86 || profile == 118 || profile == 128 || profile == 138 || profile == 139 || profile == 134 || profile == 135) {
            int chroma = in.copyUe(w);
            if (chroma == 3) in.copy(w, 1);                   // separate_colour_plane_flag
            in.copyUe(w);                                     // bit_depth_luma_minus8
            in.copyUe(w);                                     // bit_depth_chroma_minus8
            in.copy(w, 1);                                    // qpprime_y_zero_transform_bypass_flag
            if (in.copy(w, 1) == 1) {                         // seq_scaling_matrix_present_flag
                for (int i = 0; i < (chroma != 3 ? 8 : 12); i++) {
                    if (in.copy(w, 1) == 1) copyScalingList(in, w, i < 6 ? 16 : 64);
                }
            }
        }
        in.copyUe(w);                                         // log2_max_frame_num_minus4
        int pocType = in.copyUe(w);
        if (pocType == 0) {
            in.copyUe(w);                                     // log2_max_pic_order_cnt_lsb_minus4
        } else if (pocType == 1) {
            in.copy(w, 1);
            in.copySe(w);
            in.copySe(w);
            int n = in.copyUe(w);
            for (int i = 0; i < n; i++) in.copySe(w);
        }
        int maxRefFrames = in.copyUe(w);
        in.copy(w, 1);                                        // gaps_in_frame_num_value_allowed_flag
        in.copyUe(w);                                         // pic_width_in_mbs_minus1
        in.copyUe(w);                                         // pic_height_in_map_units_minus1
        if (in.copy(w, 1) == 0) in.copy(w, 1);                // frame_mbs_only_flag; mb_adaptive_frame_field_flag
        in.copy(w, 1);                                        // direct_8x8_inference_flag
        if (in.copy(w, 1) == 1) { in.copyUe(w); in.copyUe(w); in.copyUe(w); in.copyUe(w); }   // frame cropping
        boolean vui = in.read(1) == 1;
        w.put(1, 1);                                          // vui_parameters_present_flag: always now
        if (vui) {
            if (in.copy(w, 1) == 1) {                         // aspect_ratio_info_present_flag
                if (in.copy(w, 8) == 255) { in.copy(w, 16); in.copy(w, 16); }
            }
            if (in.copy(w, 1) == 1) in.copy(w, 1);            // overscan
            if (in.copy(w, 1) == 1) {                         // video_signal_type_present_flag
                in.copy(w, 3);
                in.copy(w, 1);
                if (in.copy(w, 1) == 1) { in.copy(w, 8); in.copy(w, 8); in.copy(w, 8); }
            }
            if (in.copy(w, 1) == 1) { in.copyUe(w); in.copyUe(w); }   // chroma_loc_info
            if (in.copy(w, 1) == 1) { in.copy(w, 32); in.copy(w, 32); in.copy(w, 1); }   // timing_info
            boolean nal = in.copy(w, 1) == 1;
            if (nal) copyHrd(in, w);
            boolean vcl = in.copy(w, 1) == 1;
            if (vcl) copyHrd(in, w);
            if (nal || vcl) in.copy(w, 1);                    // low_delay_hrd_flag
            in.copy(w, 1);                                    // pic_struct_present_flag
            // the old bitstream_restriction (if any) is dropped: ours follows
        } else {
            for (int i = 0; i < 8; i++) w.put(0, 1);          // aspect, overscan, signal type, chroma loc, timing, nal hrd, vcl hrd, pic_struct
        }
        w.put(1, 1);                                          // bitstream_restriction_flag
        w.put(1, 1);                                          // motion_vectors_over_pic_boundaries_flag
        w.ue(0);                                              // max_bytes_per_pic_denom
        w.ue(0);                                              // max_bits_per_mb_denom
        w.ue(16);                                             // log2_max_mv_length_horizontal
        w.ue(16);                                             // log2_max_mv_length_vertical
        w.ue(0);                                              // max_num_reorder_frames: never reorders
        w.ue(Math.max(1, maxRefFrames));                      // max_dec_frame_buffering: output at once
        w.put(1, 1);                                          // rbsp_stop_one_bit
        w.align();
        byte[] fixed = escape(w.bytes());
        byte[] nalOut = new byte[fixed.length + 1];
        nalOut[0] = b[from];
        System.arraycopy(fixed, 0, nalOut, 1, fixed.length);
        return nalOut;
    }

    private static void copyScalingList(Bits in, Writer w, int size) {
        int last = 8, next = 8;
        for (int j = 0; j < size; j++) {
            if (next != 0) {
                int delta = in.copySe(w);
                next = (last + delta + 256) % 256;
            }
            last = next == 0 ? last : next;
        }
    }

    private static void copyHrd(Bits in, Writer w) {
        int cpb = in.copyUe(w);
        in.copy(w, 4);
        in.copy(w, 4);
        for (int i = 0; i <= cpb; i++) { in.copyUe(w); in.copyUe(w); in.copy(w, 1); }
        in.copy(w, 5);
        in.copy(w, 5);
        in.copy(w, 5);
        in.copy(w, 5);
    }

    // ---- emulation prevention ---------------------------------------------------------------

    private static byte[] unescape(byte[] b, int from, int to) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(to - from);
        int zeros = 0;
        for (int i = from; i < to; i++) {
            if (zeros >= 2 && b[i] == 3) { zeros = 0; continue; }
            o.write(b[i]);
            zeros = b[i] == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static byte[] escape(byte[] r) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(r.length + 8);
        int zeros = 0;
        for (byte x : r) {
            if (zeros >= 2 && (x & 0xff) <= 3) { o.write(3); zeros = 0; }
            o.write(x);
            zeros = x == 0 ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    // ---- bits -------------------------------------------------------------------------------

    private static final class Bits {
        private final byte[] b;
        private int pos;
        Bits(byte[] b) { this.b = b; }

        int read(int n) {
            int v = 0;
            for (int i = 0; i < n; i++) {
                if (pos >= b.length * 8) throw new IllegalStateException("SPS ends early");
                v = v << 1 | (b[pos >> 3] >> (7 - (pos & 7)) & 1);
                pos++;
            }
            return v;
        }

        int copy(Writer w, int n) { int v = read(n); w.put(v, n); return v; }

        int copyUe(Writer w) {
            int zeros = 0;
            while (read(1) == 0) zeros++;
            int v = (1 << zeros) - 1 + (zeros == 0 ? 0 : read(zeros));
            w.ue(v);
            return v;
        }

        int copySe(Writer w) {
            int zeros = 0;
            while (read(1) == 0) zeros++;
            int k = (1 << zeros) - 1 + (zeros == 0 ? 0 : read(zeros));
            w.ue(k);
            return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2);
        }
    }

    private static final class Writer {
        private final ByteArrayOutputStream o = new ByteArrayOutputStream();
        private int cur, n;

        void put(int v, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                cur = cur << 1 | (v >> i & 1);
                if (++n == 8) { o.write(cur); cur = 0; n = 0; }
            }
        }

        void ue(int v) {
            int x = v + 1, len = 32 - Integer.numberOfLeadingZeros(x);
            put(0, len - 1);
            put(x, len);
        }

        void align() { while (n != 0) put(0, 1); }

        byte[] bytes() { return o.toByteArray(); }
    }
}
