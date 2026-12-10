package org.scobca.app.core

object GlobalStorage {

    private var token: String? = null

    fun getToken(): String? = token
    fun setToken(token: String?) {
        this.token = token
    }
}