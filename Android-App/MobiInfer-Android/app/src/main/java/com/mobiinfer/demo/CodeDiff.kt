package com.mobiinfer.demo

internal data class DiffLine(val prefix: Char, val content: String)

// Keep common context. For large rewrites show a single replacement instead of a quadratic matrix.
internal fun compareLines(before: String, after: String): List<DiffLine> {
    if (before == after) return emptyList()
    val a = if (before.isEmpty()) emptyList() else before.split('\n')
    val b = if (after.isEmpty()) emptyList() else after.split('\n')
    var start=0
    var tail=0
    val limit=minOf(a.size,b.size)
    while (start<limit && a[start]==b[start]) start++
    while (start+tail<limit && a[a.lastIndex-tail]==b[b.lastIndex-tail]) tail++
    val n=a.size-start-tail
    val m=b.size-start-tail
    return buildList {
        for (i in maxOf(0,start-2) until start) add(DiffLine(' ',a[i]))
        if (n.toLong()*m > 300000 || n==0 || m==0) {
            for (i in 0 until n) add(DiffLine('-',a[start+i]))
            for (j in 0 until m) add(DiffLine('+',b[start+j]))
        } else {
            val width=m+1
            val lcs=IntArray((n+1)*width)
            for (i in n-1 downTo 0) for (j in m-1 downTo 0) {
                val k=i*width+j
                lcs[k]=if (a[start+i]==b[start+j]) 1+lcs[k+width+1] else maxOf(lcs[k+width],lcs[k+1])
            }
            var i=0
            var j=0
            while (i<n || j<m) {
                val k=i*width+j
                when {
                    i<n && j<m && a[start+i]==b[start+j] -> { add(DiffLine(' ',a[start+i++])); j++ }
                    j==m || (i<n && lcs[k+width]>=lcs[k+1]) -> add(DiffLine('-',a[start+i++]))
                    else -> add(DiffLine('+',b[start+j++]))
                }
            }
        }
        for (i in 0 until minOf(2,tail)) add(DiffLine(' ',a[a.size-tail+i]))
    }
}
