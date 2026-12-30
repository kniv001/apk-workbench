package io.github.kniv001.apkworkbench.core.dex;

import com.android.tools.smali.dexlib2.Opcode;

// Kotlin's Enum.name shadows the DEX mnemonic field (e.g. "add-int/lit8").
final class Mnemonics {
    static String of(Opcode op) { return op.name; }
}
