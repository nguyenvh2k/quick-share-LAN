package me.meocoder.quickshare.data

import me.meocoder.quickshare.protocol.SharingSession

/** Preserve a provider's existing suffix; infer only a missing suffix from its declared MIME. */
internal object OutgoingFileName {
    fun resolve(displayName: String, mimeExtension: String?): String {
        val name = SharingSession.safeName(displayName)
        val suffix = name.substringAfterLast('.', "")
        if ('.' in name && suffix.isNotBlank()) return name
        val extension = mimeExtension?.lowercase(java.util.Locale.ROOT)
            ?.takeIf { it.matches(Regex("[a-z0-9]{1,10}")) } ?: return name
        return name.trimEnd('.').take(120 - extension.length - 1) + "." + extension
    }
}
