package core

class FsOperationException(val errorCode: Int, message: String) : RuntimeException(message)
