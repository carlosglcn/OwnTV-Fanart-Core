package tv.own.owntv.core.database.entity

/** glcn: a channel's name and logo, for picking a playlist's logo from its own channels. */
data class ChannelLogoProjection(
    val name: String,
    val logoUrl: String,
)
