import CryptoKit
import Foundation

/// secp256k1 (a curva do Ethereum), escrita aqui sem biblioteca de terceiros: só o necessário para (1) derivar o endereço da chave de PAPEL (dono C)
/// e (2) assinar transações comuns. Lenta e simples de propósito (uso raro). Conferida por vetores públicos e pela rede (ecrecover).
/// Números: 4 limbs de 64 bits, little-endian.
public enum Secp256k1 {
    public typealias L = [UInt64]

    static let p: L = be("fffffffffffffffffffffffffffffffffffffffffffffffffffffffefffffc2f")
    public static let nBytes: [UInt8] = SafeWebAuthn.hexBytes("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141")!
    static let n: L = fromBytes(nBytes)
    static let halfN: L = be("7fffffffffffffffffffffffffffffff5d576e7357a4501ddfe92f46681b20a0")
    static let gx: L = be("79be667ef9dcbbac55a06295ce870b07029bfcdb2dce28d959f2815b16f81798")
    static let gy: L = be("483ada7726a3c4655da4fbfc0e1108a8fd17b448a68554199c47d08ffb10d4b8")
    static let zero: L = [0, 0, 0, 0]
    static let one: L = [1, 0, 0, 0]

    // MARK: inteiros de 256 bits

    static func be(_ hex: String) -> L { fromBytes(SafeWebAuthn.hexBytes(hex)!) }

    public static func fromBytes(_ b: [UInt8]) -> L {
        precondition(b.count == 32)
        var l = zero
        for i in 0..<4 {
            var w: UInt64 = 0
            for j in 0..<8 { w = w << 8 | UInt64(b[(3 - i) * 8 + j]) }
            l[i] = w
        }
        return l
    }

    public static func toBytes(_ a: L) -> [UInt8] {
        var out = [UInt8](repeating: 0, count: 32)
        for i in 0..<4 {
            for j in 0..<8 { out[(3 - i) * 8 + j] = UInt8((a[i] >> UInt64(56 - 8 * j)) & 0xff) }
        }
        return out
    }

    public static func cmp(_ a: L, _ b: L) -> Int {
        for i in stride(from: 3, through: 0, by: -1) where a[i] != b[i] {
            return a[i] < b[i] ? -1 : 1
        }
        return 0
    }

    static func isZero(_ a: L) -> Bool { a == zero }

    static func addc(_ a: L, _ b: L) -> (L, UInt64) {
        var r = zero
        var c: UInt64 = 0
        for i in 0..<4 {
            let (s1, o1) = a[i].addingReportingOverflow(b[i])
            let (s2, o2) = s1.addingReportingOverflow(c)
            r[i] = s2
            c = (o1 ? 1 : 0) + (o2 ? 1 : 0)
        }
        return (r, c)
    }

    public static func subb(_ a: L, _ b: L) -> (L, UInt64) {
        var r = zero
        var br: UInt64 = 0
        for i in 0..<4 {
            let (d1, o1) = a[i].subtractingReportingOverflow(b[i])
            let (d2, o2) = d1.subtractingReportingOverflow(br)
            r[i] = d2
            br = (o1 ? 1 : 0) + (o2 ? 1 : 0)
        }
        return (r, br)
    }

    static func mulWide(_ a: L, _ b: L) -> [UInt64] {
        var w = [UInt64](repeating: 0, count: 8)
        for i in 0..<4 {
            var carry: UInt64 = 0
            for j in 0..<4 {
                let (hi, lo) = a[i].multipliedFullWidth(by: b[j])
                let (s1, o1) = w[i + j].addingReportingOverflow(lo)
                let (s2, o2) = s1.addingReportingOverflow(carry)
                w[i + j] = s2
                carry = hi &+ (o1 ? 1 : 0) &+ (o2 ? 1 : 0)
            }
            w[i + 4] = carry
        }
        return w
    }

    // MARK: módulo p (p = 2^256 − C)

    static let c: UInt64 = 0x1_0000_03D1

    static func reduceP(_ w: [UInt64]) -> L {
        // lo + hi·C (hi·C cabe em 5 limbs)
        var m = [UInt64](repeating: 0, count: 5)
        var carry: UInt64 = 0
        for i in 0..<4 {
            let (hi, lo) = w[4 + i].multipliedFullWidth(by: c)
            let (s, o) = lo.addingReportingOverflow(carry)
            m[i] = s
            carry = hi &+ (o ? 1 : 0)
        }
        m[4] = carry
        var (r, c1) = addc(Array(w[0..<4]), Array(m[0..<4]))
        var top = m[4] &+ c1
        // dobra de novo o que passou de 2^256
        while top != 0 {
            let (hi, lo) = top.multipliedFullWidth(by: c)
            let (r2, c2) = addc(r, [lo, hi, 0, 0])
            r = r2
            top = c2
        }
        if cmp(r, p) >= 0 { r = subb(r, p).0 }
        return r
    }

    static func addP(_ a: L, _ b: L) -> L {
        let (s, c) = addc(a, b)
        return c == 1 || cmp(s, p) >= 0 ? subb(s, p).0 : s
    }

    static func subP(_ a: L, _ b: L) -> L {
        let (d, br) = subb(a, b)
        return br == 1 ? addc(d, p).0 : d
    }

    static func mulP(_ a: L, _ b: L) -> L { reduceP(mulWide(a, b)) }

    static func powP(_ a: L, _ e: L) -> L {
        var r = one
        for i in stride(from: 255, through: 0, by: -1) {
            r = mulP(r, r)
            if (e[i / 64] >> UInt64(i % 64)) & 1 == 1 { r = mulP(r, a) }
        }
        return r
    }

    static func invP(_ a: L) -> L { powP(a, subb(p, [2, 0, 0, 0]).0) }

    // MARK: módulo n (genérico, bit a bit)

    static func modN(_ w: [UInt64]) -> L {
        var r = zero
        for i in stride(from: w.count * 64 - 1, through: 0, by: -1) {
            let carryOut = r[3] >> 63
            r = [r[0] << 1 | ((w[i / 64] >> UInt64(i % 64)) & 1), r[1] << 1 | r[0] >> 63, r[2] << 1 | r[1] >> 63, r[3] << 1 | r[2] >> 63]
            if carryOut == 1 || cmp(r, n) >= 0 { r = subb(r, n).0 }
        }
        return r
    }

    static func addN(_ a: L, _ b: L) -> L {
        let (s, c) = addc(a, b)
        return c == 1 || cmp(s, n) >= 0 ? subb(s, n).0 : s
    }

    static func mulN(_ a: L, _ b: L) -> L { modN(mulWide(a, b)) }

    static func invN(_ a: L) -> L {
        let e = subb(n, [2, 0, 0, 0]).0
        var r = one
        for i in stride(from: 255, through: 0, by: -1) {
            r = mulN(r, r)
            if (e[i / 64] >> UInt64(i % 64)) & 1 == 1 { r = mulN(r, a) }
        }
        return r
    }

    // MARK: pontos (coordenadas jacobianas)

    struct J {
        var x: L, y: L, z: L
        static let inf = J(x: one, y: one, z: zero)
        var isInf: Bool { Secp256k1.isZero(z) }
    }

    static func dbl(_ q: J) -> J {
        if q.isInf || isZero(q.y) { return .inf }
        let yy = mulP(q.y, q.y)
        let s = mulP([4, 0, 0, 0], mulP(q.x, yy))
        let m = mulP([3, 0, 0, 0], mulP(q.x, q.x))
        let x3 = subP(mulP(m, m), addP(s, s))
        let y3 = subP(mulP(m, subP(s, x3)), mulP([8, 0, 0, 0], mulP(yy, yy)))
        let z3 = mulP(addP(q.y, q.y), q.z)
        return J(x: x3, y: y3, z: z3)
    }

    static func add(_ a: J, _ b: J) -> J {
        if a.isInf { return b }
        if b.isInf { return a }
        let z1z1 = mulP(a.z, a.z), z2z2 = mulP(b.z, b.z)
        let u1 = mulP(a.x, z2z2), u2 = mulP(b.x, z1z1)
        let s1 = mulP(a.y, mulP(b.z, z2z2)), s2 = mulP(b.y, mulP(a.z, z1z1))
        if u1 == u2 { return s1 == s2 ? dbl(a) : .inf }
        let h = subP(u2, u1), r = subP(s2, s1)
        let hh = mulP(h, h), hhh = mulP(h, hh)
        let v = mulP(u1, hh)
        let x3 = subP(subP(mulP(r, r), hhh), addP(v, v))
        let y3 = subP(mulP(r, subP(v, x3)), mulP(s1, hhh))
        let z3 = mulP(h, mulP(a.z, b.z))
        return J(x: x3, y: y3, z: z3)
    }

    static func mul(_ k: L, _ q: J) -> J {
        var r = J.inf
        for i in stride(from: 255, through: 0, by: -1) {
            r = dbl(r)
            if (k[i / 64] >> UInt64(i % 64)) & 1 == 1 { r = add(r, q) }
        }
        return r
    }

    static let g = J(x: gx, y: gy, z: one)

    static func affine(_ q: J) -> (L, L)? {
        if q.isInf { return nil }
        let zi = invP(q.z), zi2 = mulP(zi, zi)
        return (mulP(q.x, zi2), mulP(q.y, mulP(zi2, zi)))
    }

    // MARK: API

    public enum KeyError: Error, Equatable {
        case invalidKey, invalidSignature
    }

    public static func isValidPrivateKey(_ k: [UInt8]) -> Bool {
        k.count == 32 && !isZero(fromBytes(k)) && cmp(fromBytes(k), n) < 0
    }

    /// x||y (64 bytes) da chave pública.
    public static func publicKey(_ priv: [UInt8]) throws -> [UInt8] {
        guard isValidPrivateKey(priv), let (x, y) = affine(mul(fromBytes(priv), g)) else { throw KeyError.invalidKey }
        return toBytes(x) + toBytes(y)
    }

    public static func compressed(_ pub: [UInt8]) -> [UInt8] {
        [pub[63] & 1 == 1 ? 0x03 : 0x02] + Array(pub[0..<32])
    }

    /// Endereço Ethereum com a soma de verificação (EIP-55).
    public static func address(_ pub: [UInt8]) -> String {
        let a = SafeWebAuthn.hex(Keccak256.hash(Data(pub)).suffix(20))
        let h = [UInt8](Keccak256.hash(Data(a.utf8)))
        return "0x" + String(a.enumerated().map { i, ch in
            let nib = i % 2 == 0 ? h[i / 2] >> 4 : h[i / 2] & 0x0f
            return nib >= 8 ? Character(ch.uppercased()) : ch
        })
    }

    /// (k + t) mod n — usado na derivação BIP32.
    static func addMod(_ k: [UInt8], _ t: [UInt8]) -> [UInt8] { toBytes(addN(fromBytes(k), fromBytes(t))) }

    /// Assinatura ECDSA determinística (RFC 6979, HMAC-SHA256), s baixo, com o bit de recuperação (yParity).
    public static func sign(hash: [UInt8], priv: [UInt8]) throws -> (r: [UInt8], s: [UInt8], recId: UInt8) {
        guard hash.count == 32, isValidPrivateKey(priv) else { throw KeyError.invalidKey }
        let d = fromBytes(priv)
        let z = modN(fromBytes(hash) + [0, 0, 0, 0])
        var v = [UInt8](repeating: 1, count: 32)
        var key = [UInt8](repeating: 0, count: 32)
        func hmac(_ k: [UInt8], _ parts: [UInt8]...) -> [UInt8] {
            var h = HMAC<SHA256>(key: SymmetricKey(data: k))
            for p in parts { h.update(data: p) }
            return [UInt8](h.finalize())
        }
        let x = priv, h1 = toBytes(z)
        key = hmac(key, v, [0], x, h1)
        v = hmac(key, v)
        key = hmac(key, v, [1], x, h1)
        v = hmac(key, v)
        while true {
            v = hmac(key, v)
            let k = fromBytes(v)
            if !isZero(k), cmp(k, n) < 0, let (rx, ry) = affine(mul(k, g)) {
                let r = modN(rx + [0, 0, 0, 0])
                var s = mulN(invN(k), addN(z, mulN(r, d)))
                if !isZero(r), !isZero(s) {
                    var rec: UInt8 = (ry[0] & 1 == 1 ? 1 : 0) | (cmp(rx, n) >= 0 ? 2 : 0)
                    if cmp(s, halfN) > 0 {
                        s = subb(n, s).0
                        rec ^= 1
                    }
                    return (toBytes(r), toBytes(s), rec)
                }
            }
            key = hmac(key, v, [0])
            v = hmac(key, v)
        }
    }

    /// ecrecover: a chave pública (x||y) que assinou `hash`. Para conferir assinaturas sem confiar em ninguém.
    public static func recover(hash: [UInt8], r rb: [UInt8], s sb: [UInt8], recId: UInt8) throws -> [UInt8] {
        let r = fromBytes(rb), s = fromBytes(sb)
        guard recId < 2, !isZero(r), cmp(r, n) < 0, !isZero(s), cmp(s, n) < 0, cmp(r, p) < 0 else { throw KeyError.invalidSignature }
        // y² = x³ + 7; p ≡ 3 (mod 4) → y = (y²)^((p+1)/4)
        let y2 = addP(mulP(mulP(r, r), r), [7, 0, 0, 0])
        let e = toBytes(addc(p, one).0)
        var eShift = fromBytes(e)
        // (p+1)/4: desloca 2 bits à direita
        eShift = [eShift[0] >> 2 | eShift[1] << 62, eShift[1] >> 2 | eShift[2] << 62, eShift[2] >> 2 | eShift[3] << 62, eShift[3] >> 2]
        var y = powP(y2, eShift)
        guard mulP(y, y) == y2 else { throw KeyError.invalidSignature }
        if (y[0] & 1) != UInt64(recId & 1) { y = subP(zero, y) }
        let bigR = J(x: r, y: y, z: one)
        let z = modN(fromBytes(hash) + [0, 0, 0, 0])
        let ri = invN(r)
        let u1 = mulN(subb(n, z).0 == n ? zero : subb(n, z).0, ri)
        let u2 = mulN(s, ri)
        guard let (qx, qy) = affine(add(mul(u1, g), mul(u2, bigR))) else { throw KeyError.invalidSignature }
        return toBytes(qx) + toBytes(qy)
    }
}
