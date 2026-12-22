package app.pulse4.sharing

/**
 * Grant, který sdílí jen tréninkový plán (A-02, H2-04): nenese žádná zdravotní data, jen práva k plánům. Editory
 * sdílení dat ho nesmějí slučovat se svými granty ani odvolávat; spravuje ho obrazovka tréninkového plánu.
 */
val ShareGrant.isPlanOnly: Boolean get() = fields.isEmpty() && planRights.isNotEmpty()
