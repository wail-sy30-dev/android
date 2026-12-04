package desu.inugram.helpers.privatenet

/** Stories on the private server are always public: the stock "Everyone" label reads "Public" there. */
object PnStoryLabel {
    @JvmStatic
    fun everyone(stock: String): String = if (PnVirtualAccount.hasSession()) PnReels.t("Public", "عام") else stock
}
