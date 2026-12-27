package io.github.ikutakanpani.netplayer.source

import io.github.ikutakanpani.netplayer.FileSource
import io.github.ikutakanpani.netplayer.Server
import io.github.ikutakanpani.netplayer.ServerType

/** サーバの種類に合う FileSource を作る。 */
object FileSources {
    /**
     * 画面のスレッドでは呼ばない（WebDAV は、ここで TLS の準備をするので少し時間がかかる。
     * SMB のライブラリは作る時点でネットワークに触るので、最初に使うときまで作らないが、それも画面でないスレッドで起きる）。
     * @param password 保存してあるパスワード（ServerStore.password）。なければ null
     */
    fun open(server: Server, password: String?): FileSource = when (server.type) {
        ServerType.SMB -> SmbSource(server, password)
        ServerType.WEBDAV -> WebDavSource(server, password)
    }
}
