import { useState, useEffect, useCallback } from 'react'
import { useNavigate } from 'react-router-dom'
import { getMasterLedger, getMasterLedgerDetail, getAllPayments, getPayments } from '../api'
import {
  RefreshCw,
  FileText,
  AlertTriangle,
  Search,
  ChevronLeft,
  ChevronRight,
  Eye,
  X,
  Layers,
  CreditCard,
  Clock
} from 'lucide-react'

const STATUS_OPTIONS = [
  '', 'CREATED', 'PENDING', 'PARTIALLY_PAID', 'PAID', 'OVERPAID',
  'FAILED', 'CANCELLED', 'EXPIRED', 'PARTIALLY_REFUNDED', 'REFUNDED'
]

const PROVIDER_OPTIONS = ['', 'SABBPE_PBL', 'SABBPE_GATEWAY', 'EASEBUZZ', 'QR_SIMULATOR', 'MANUAL']
const METHOD_OPTIONS = ['', 'PBL', 'QR', 'EASEBUZZ', 'QR_SIMULATOR', 'UPI', 'CARD']

function badgeClassFor(status) {
  const s = String(status || '').toUpperCase()
  if (s === 'PAID' || s === 'SUCCESS') return 'status-success'
  if (['FAILED', 'FAILURE', 'CANCELLED', 'EXPIRED', 'TIMEOUT', 'INITIATION_FAILED', 'OVERPAID', 'REFUNDED'].includes(s)) {
    return 'status-failed'
  }
  return 'status-pending'
}

export default function TransactionsPage() {
  const navigate = useNavigate()
  const [view, setView] = useState('master')

  // Paginated Master Ledger state
  const [ledger, setLedger] = useState({ content: [], page: 0, size: 15, totalElements: 0, totalPages: 0 })
  const [allPayments, setAllPayments] = useState({ content: [], page: 0, size: 15, totalElements: 0, totalPages: 0 })
  const [filters, setFilters] = useState({
    page: 0,
    size: 15,
    search: '',
    status: '',
    mode: '',
    provider: '',
    method: '',
    fromDate: '',
    toDate: ''
  })
  const [searchDraft, setSearchDraft] = useState('')
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')

  // Master Detail drawer state
  const [selectedMaster, setSelectedMaster] = useState(null)
  const [detailLoading, setDetailLoading] = useState(false)
  const [detailError, setDetailError] = useState('')

  // Secondary Payments list state
  const [payments, setPayments] = useState([])
  const [paymentsLoading, setPaymentsLoading] = useState(false)

  const money = (val) => (val == null || Number.isNaN(Number(val)))
    ? '—'
    : `₹${Number(val).toLocaleString('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`

  const formatDate = (val) => {
    if (!val) return 'Legacy / Unknown'
    const d = new Date(val)
    return Number.isNaN(d.getTime()) ? String(val) : d.toLocaleString('en-IN')
  }

  const loadMasterLedger = useCallback(async (activeFilters) => {
    setLoading(true)
    setError('')
    try {
      const data = await getMasterLedger(activeFilters)
      setLedger({
        content: Array.isArray(data?.content) ? data.content : [],
        page: data?.page ?? 0,
        size: data?.size ?? 15,
        totalElements: data?.totalElements ?? 0,
        totalPages: data?.totalPages ?? 0
      })
    } catch (err) {
      setError(err.message || 'Unable to load unified master transaction ledger')
    } finally {
      setLoading(false)
    }
  }, [])

  const loadDirectPayments = useCallback(async () => {
    setPaymentsLoading(true)
    try {
      const data = await getPayments()
      setPayments(Array.isArray(data) ? data : [])
    } catch (err) {
      setError(err.message || 'Unable to load payments list')
    } finally {
      setPaymentsLoading(false)
    }
  }, [])

  const loadAllPayments = useCallback(async (activeFilters) => {
    setLoading(true)
    setError('')
    try {
      const data = await getAllPayments(activeFilters)
      setAllPayments({
        content: Array.isArray(data?.content) ? data.content : [],
        page: data?.page ?? 0,
        size: data?.size ?? 15,
        totalElements: data?.totalElements ?? 0,
        totalPages: data?.totalPages ?? 0
      })
    } catch (err) {
      setError(err.message || 'Unable to load all payments')
    } finally {
      setLoading(false)
    }
  }, [])

  useEffect(() => {
    if (view === 'all') {
      loadAllPayments(filters)
    }
  }, [view, filters, loadAllPayments])

  useEffect(() => {
    let active = true
    getMasterLedger(filters)
      .then((data) => {
        if (!active) return
        setLedger({
          content: Array.isArray(data?.content) ? data.content : [],
          page: data?.page ?? 0,
          size: data?.size ?? 15,
          totalElements: data?.totalElements ?? 0,
          totalPages: data?.totalPages ?? 0
        })
        setError('')
      })
      .catch((err) => {
        if (active) setError(err.message || 'Unable to load unified master transaction ledger')
      })
      .finally(() => {
        if (active) setLoading(false)
      })
    return () => { active = false }
  }, [filters])

  useEffect(() => {
    if (view !== 'payments') return
    let active = true
    getPayments()
      .then((data) => {
        if (active) setPayments(Array.isArray(data) ? data : [])
      })
      .catch((err) => {
        if (active) setError(err.message || 'Unable to load payments list')
      })
      .finally(() => {
        if (active) setPaymentsLoading(false)
      })
    return () => { active = false }
  }, [view])

  const openMasterDetail = async (masterRefOrId) => {
    setDetailLoading(true)
    setDetailError('')
    try {
      const detail = await getMasterLedgerDetail(masterRefOrId)
      setSelectedMaster(detail)
    } catch (err) {
      setDetailError(err.message || 'Unable to load master transaction details')
    } finally {
      setDetailLoading(false)
    }
  }

  const handleSearchSubmit = (e) => {
    e.preventDefault()
    setFilters((prev) => ({ ...prev, search: searchDraft.trim(), page: 0 }))
  }

  const handleResetFilters = () => {
    setSearchDraft('')
    setFilters({
      page: 0,
      size: 15,
      search: '',
      status: '',
      mode: '',
      provider: '',
      method: '',
      fromDate: '',
      toDate: ''
    })
  }

  return (
    <div className="page-wrapper">
      <div className="card">
        <div className="card-header">
          <div>
            <h3>Unified Master Transaction Ledger</h3>
            <p className="card-subtitle">
              One master transaction per original bill with complete gateway, split allocation, and retry attempt history
            </p>
          </div>
          <button
            className="btn-secondary"
            onClick={() => (view === 'master' ? loadMasterLedger(filters) : loadDirectPayments())}
            disabled={loading || paymentsLoading}
          >
            <RefreshCw size={16} className={(loading || paymentsLoading) ? 'spin' : ''} />
            <span>{(loading || paymentsLoading) ? 'Refreshing...' : 'Refresh Ledger'}</span>
          </button>
        </div>

        {error && (
          <div className="alert-box alert-danger">
            <AlertTriangle size={18} />
            <span>{error}</span>
          </div>
        )}

        <div className="tab-pills-bar">
          <button
            className={`tab-pill ${view === 'master' ? 'active' : ''}`}
            onClick={() => setView('master')}
          >
            <Layers size={15} style={{ display: 'inline', verticalAlign: -2, marginRight: 6 }} />
            <span>Master Transactions</span>
            <span className="tab-pill-count">{ledger.totalElements}</span>
          </button>
          <button
            className={`tab-pill ${view === 'payments' ? 'active' : ''}`}
            onClick={() => setView('payments')}
          >
            <CreditCard size={15} style={{ display: 'inline', verticalAlign: -2, marginRight: 6 }} />
            <span>Individual Attempts (Payments)</span>
            {payments.length > 0 && <span className="tab-pill-count">{payments.length}</span>}
          </button>
          <button
            className={`tab-pill ${view === 'all' ? 'active' : ''}`}
            onClick={() => setView('all')}
          >
            <Layers size={15} style={{ display: 'inline', verticalAlign: -2, marginRight: 6 }} />
            <span>All Payments</span>
            {allPayments.totalElements > 0 && <span className="tab-pill-count">{allPayments.totalElements}</span>}
          </button>
        </div>

        {view === 'master' && (
          <>
            {/* Search & Filter Controls */}
            <form
              onSubmit={handleSearchSubmit}
              style={{
                display: 'grid',
                gridTemplateColumns: 'repeat(auto-fit, minmax(150px, 1fr))',
                gap: '10px',
                marginBottom: '16px',
                padding: '12px',
                borderRadius: '10px',
                background: '#f8fafc',
                border: '1px solid #e2e8f0'
              }}
            >
              <div style={{ gridColumn: 'span 2', display: 'flex', gap: '8px' }}>
                <input
                  type="text"
                  placeholder="Search Master Ref, Payment ID, Order Ref, Provider Ref, Customer..."
                  value={searchDraft}
                  onChange={(e) => setSearchDraft(e.target.value)}
                  style={{ flex: 1, padding: '8px 10px', borderRadius: '8px', border: '1px solid #cbd5e1' }}
                />
                <button type="submit" className="btn-primary btn-sm">
                  <Search size={14} style={{ display: 'inline', verticalAlign: -2 }} /> Search
                </button>
              </div>

              <select
                value={filters.status}
                onChange={(e) => setFilters((p) => ({ ...p, status: e.target.value, page: 0 }))}
                style={{ padding: '8px', borderRadius: '8px', border: '1px solid #cbd5e1' }}
              >
                {STATUS_OPTIONS.map((st) => (
                  <option key={st || 'ALL'} value={st}>{st ? `Status: ${st}` : 'All Statuses'}</option>
                ))}
              </select>

              <select
                value={filters.mode}
                onChange={(e) => setFilters((p) => ({ ...p, mode: e.target.value, page: 0 }))}
                style={{ padding: '8px', borderRadius: '8px', border: '1px solid #cbd5e1' }}
              >
                <option value="">All Types (Split &amp; Normal)</option>
                <option value="STANDALONE">Normal (Standalone)</option>
                <option value="SPLIT">Split Payments</option>
              </select>

              <select
                value={filters.provider}
                onChange={(e) => setFilters((p) => ({ ...p, provider: e.target.value, page: 0 }))}
                style={{ padding: '8px', borderRadius: '8px', border: '1px solid #cbd5e1' }}
              >
                {PROVIDER_OPTIONS.map((pv) => (
                  <option key={pv || 'ALL'} value={pv}>{pv ? `Provider: ${pv}` : 'All Providers'}</option>
                ))}
              </select>

              <select
                value={filters.method}
                onChange={(e) => setFilters((p) => ({ ...p, method: e.target.value, page: 0 }))}
                style={{ padding: '8px', borderRadius: '8px', border: '1px solid #cbd5e1' }}
              >
                {METHOD_OPTIONS.map((m) => (
                  <option key={m || 'ALL'} value={m}>{m ? `Method: ${m}` : 'All Methods'}</option>
                ))}
              </select>

              <input
                type="date"
                title="From Date"
                value={filters.fromDate}
                onChange={(e) => setFilters((p) => ({ ...p, fromDate: e.target.value, page: 0 }))}
                style={{ padding: '8px', borderRadius: '8px', border: '1px solid #cbd5e1' }}
              />

              <input
                type="date"
                title="To Date"
                value={filters.toDate}
                onChange={(e) => setFilters((p) => ({ ...p, toDate: e.target.value, page: 0 }))}
                style={{ padding: '8px', borderRadius: '8px', border: '1px solid #cbd5e1' }}
              />

              <button type="button" className="btn-secondary btn-sm" onClick={handleResetFilters}>
                Clear Filters
              </button>
            </form>

            {/* Master Ledger Table */}
            <div className="table-wrapper">
              <table className="data-table">
                <thead>
                  <tr>
                    <th>Master Ref</th>
                    <th>Customer</th>
                    <th>Mode</th>
                    <th>Original Bill</th>
                    <th>Total Paid</th>
                    <th>Remaining</th>
                    <th>Status</th>
                    <th>Methods</th>
                    <th>Attempts</th>
                    <th>Date &amp; Time</th>
                    <th>Details</th>
                  </tr>
                </thead>
                <tbody>
                  {loading ? (
                    <tr><td colSpan="11" className="table-loading">Loading unified ledger...</td></tr>
                  ) : ledger.content.length === 0 ? (
                    <tr><td colSpan="11" className="table-empty">No matching master transactions found.</td></tr>
                  ) : (
                    ledger.content.map((m) => (
                      <tr key={m.id}>
                        <td className="font-mono">
                          <strong>{m.masterRef}</strong>
                          {m.originalOrderRef && (
                            <div className="text-muted" style={{ fontSize: '11px' }}>{m.originalOrderRef}</div>
                          )}
                        </td>
                        <td><strong>{m.customerName || 'Customer'}</strong></td>
                        <td>
                          <span className="badge badge-outline">{m.transactionMode}</span>
                        </td>
                        <td><strong>{money(m.billAmount)}</strong></td>
                        <td className="text-success">
                          <strong>{money(m.netPaidAmount)}</strong>
                          {Number(m.refundedAmount) > 0 && (
                            <div style={{ fontSize: '11px', color: '#b45309' }}>
                              Refunded: {money(m.refundedAmount)}
                            </div>
                          )}
                        </td>
                        <td className={Number(m.remainingAmount) > 0 ? 'text-danger' : 'text-muted'}>
                          {money(m.remainingAmount)}
                          {Number(m.overpaidAmount) > 0 && (
                            <div style={{ fontSize: '11px', color: '#dc2626', fontWeight: 600 }}>
                              Overpaid: {money(m.overpaidAmount)}
                            </div>
                          )}
                        </td>
                        <td>
                          <span className={`badge ${badgeClassFor(m.status)}`}>{m.status}</span>
                        </td>
                        <td style={{ fontSize: '12px' }}>{m.paymentMethodSummary || '—'}</td>
                        <td className="font-mono">{m.attemptCount}</td>
                        <td style={{ fontSize: '12px' }}>{formatDate(m.createdAt)}</td>
                        <td>
                          <button
                            className="btn-sm"
                            onClick={() => openMasterDetail(m.masterRef)}
                          >
                            <Eye size={14} style={{ display: 'inline', verticalAlign: -2 }} />
                            <span> View</span>
                          </button>
                        </td>
                      </tr>
                    ))
                  )}
                </tbody>
              </table>
            </div>

            {/* Pagination Controls */}
            {ledger.totalPages > 1 && (
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginTop: '14px' }}>
                <span className="text-muted" style={{ fontSize: '13px' }}>
                  Showing page {ledger.page + 1} of {ledger.totalPages} ({ledger.totalElements} total master bills)
                </span>
                <div style={{ display: 'flex', gap: '8px' }}>
                  <button
                    className="btn-secondary btn-sm"
                    disabled={ledger.page <= 0 || loading}
                    onClick={() => setFilters((p) => ({ ...p, page: Math.max(0, p.page - 1) }))}
                  >
                    <ChevronLeft size={14} style={{ display: 'inline', verticalAlign: -2 }} /> Previous
                  </button>
                  <button
                    className="btn-secondary btn-sm"
                    disabled={ledger.page + 1 >= ledger.totalPages || loading}
                    onClick={() => setFilters((p) => ({ ...p, page: p.page + 1 }))}
                  >
                    Next <ChevronRight size={14} style={{ display: 'inline', verticalAlign: -2 }} />
                  </button>
                </div>
              </div>
            )}
          </>
        )}

        {view === 'all' && (
          <>
            <div className="table-wrapper">
              <table className="data-table">
                <thead>
                  <tr>
                    <th>Type</th>
                    <th>Master Ref</th>
                    <th>Attempt / Payment</th>
                    <th>Mode</th>
                    <th>Provider / Method</th>
                    <th>Customer</th>
                    <th>Amount</th>
                    <th>Status</th>
                    <th>Created</th>
                  </tr>
                </thead>
                <tbody>
                  {loading ? (
                    <tr><td colSpan="9" className="table-empty">Loading all payments...</td></tr>
                  ) : allPayments.content.length === 0 ? (
                    <tr><td colSpan="9" className="table-empty">No matching payments found.</td></tr>
                  ) : allPayments.content.map((row) => (
                    <tr key={`${row.recordType}-${row.id}`}>
                      <td>
                        <span className={`badge ${row.recordType === 'MASTER' ? 'status-success' : 'status-pending'}`}>
                          {row.recordType}
                        </span>
                      </td>
                      <td><strong>{row.masterRef || '—'}</strong></td>
                      <td>
                        {row.recordType === 'ATTEMPT'
                          ? `#${row.attemptNumber ?? '—'} (Pay #${row.paymentId ?? '—'})`
                          : (row.orderRef || '—')}
                      </td>
                      <td>{row.transactionMode || '—'}</td>
                      <td>{row.gatewayProvider || '—'} / {row.paymentMethod || '—'}</td>
                      <td>{row.customerName || '—'}</td>
                      <td>{money(row.amount)}</td>
                      <td><span className={`badge ${badgeClassFor(row.status)}`}>{row.status}</span></td>
                      <td>{formatDate(row.createdAt)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            {allPayments.totalPages > 1 && (
              <div className="pagination-bar">
                <span>Page {allPayments.page + 1} of {allPayments.totalPages} ({allPayments.totalElements} records)</span>
                <div className="pagination-actions">
                  <button
                    className="btn-secondary btn-sm"
                    disabled={allPayments.page <= 0 || loading}
                    onClick={() => setFilters((p) => ({ ...p, page: Math.max(0, p.page - 1) }))}
                  >
                    <ChevronLeft size={14} style={{ display: 'inline', verticalAlign: -2 }} /> Prev
                  </button>
                  <button
                    className="btn-secondary btn-sm"
                    disabled={allPayments.page + 1 >= allPayments.totalPages || loading}
                    onClick={() => setFilters((p) => ({ ...p, page: p.page + 1 }))}
                  >
                    Next <ChevronRight size={14} style={{ display: 'inline', verticalAlign: -2 }} />
                  </button>
                </div>
              </div>
            )}
          </>
        )}

        {view === 'payments' && (
          <div className="table-wrapper">
            <table className="data-table">
              <thead>
                <tr>
                  <th>Payment ID</th>
                  <th>Master Ref</th>
                  <th>Attempt #</th>
                  <th>Customer Name</th>
                  <th>Order Reference</th>
                  <th>Provider / Method</th>
                  <th>Amount</th>
                  <th>Status</th>
                  <th>Actions</th>
                </tr>
              </thead>
              <tbody>
                {paymentsLoading ? (
                  <tr><td colSpan="9" className="table-loading">Querying authorized payments...</td></tr>
                ) : payments.length === 0 ? (
                  <tr><td colSpan="9" className="table-empty">No authorized payments recorded yet.</td></tr>
                ) : (
                  payments.map((p) => (
                    <tr key={p.id}>
                      <td className="font-mono"><strong>#{p.id}</strong></td>
                      <td className="font-mono">
                        {p.masterRef ? (
                          <button
                            className="btn-text"
                            onClick={() => openMasterDetail(p.masterRef)}
                          >
                            {p.masterRef}
                          </button>
                        ) : '—'}
                      </td>
                      <td className="font-mono">{p.attemptNumber ?? '—'}</td>
                      <td><strong>{p.customerName || 'Customer'}</strong></td>
                      <td className="font-mono text-muted">{p.merchantOrderRef || p.pblOrderRef || '—'}</td>
                      <td>{p.gatewayProvider || p.paymentMethod || 'SabbPe'}</td>
                      <td><strong>{money(p.amount)}</strong></td>
                      <td><span className={`badge ${badgeClassFor(p.status)}`}>{p.status}</span></td>
                      <td>
                        <button
                          className="btn-sm"
                          onClick={() => navigate(`/receipt/${p.id}${p.receiptToken ? `?token=${encodeURIComponent(p.receiptToken)}` : ''}`)}
                        >
                          <FileText size={14} style={{ display: 'inline', verticalAlign: -2 }} />
                          <span> Receipt</span>
                        </button>
                      </td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Master Transaction Detail Panel */}
      {(selectedMaster || detailLoading || detailError) && (
        <div className="card" style={{ marginTop: '20px', border: '1px solid #cbd5e1' }}>
          <div className="card-header">
            <div>
              <h3>
                Master Bill Detail: {selectedMaster?.masterRef || 'Loading...'}
              </h3>
              <p className="card-subtitle">
                Original Order: {selectedMaster?.originalOrderRef || '—'} · Mode: {selectedMaster?.transactionMode || '—'}
              </p>
            </div>
            <button
              className="btn-secondary btn-sm"
              onClick={() => { setSelectedMaster(null); setDetailError('') }}
            >
              <X size={15} style={{ display: 'inline', verticalAlign: -2 }} /> Close
            </button>
          </div>

          {detailError && (
            <div className="alert-box alert-danger">
              <AlertTriangle size={18} />
              <span>{detailError}</span>
            </div>
          )}

          {detailLoading ? (
            <p className="table-loading">Loading master bill &amp; attempt history...</p>
          ) : selectedMaster && (
            <>
              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: 'repeat(auto-fit, minmax(170px, 1fr))',
                  gap: '12px',
                  marginBottom: '18px'
                }}
              >
                <div className="qr-meta-box">
                  <div className="text-muted" style={{ fontSize: '12px' }}>Customer</div>
                  <strong>{selectedMaster.customerName || '—'}</strong>
                  <div className="text-muted" style={{ fontSize: '12px' }}>{selectedMaster.customerEmail || ''}</div>
                </div>
                <div className="qr-meta-box">
                  <div className="text-muted" style={{ fontSize: '12px' }}>Original Bill</div>
                  <strong>{money(selectedMaster.billAmount)}</strong>
                  <div className="text-muted" style={{ fontSize: '12px' }}>{selectedMaster.currencyCode}</div>
                </div>
                <div className="qr-meta-box">
                  <div className="text-muted" style={{ fontSize: '12px' }}>Net Collected / Gross</div>
                  <strong className="text-success">{money(selectedMaster.netPaidAmount)}</strong>
                  <div className="text-muted" style={{ fontSize: '12px' }}>
                    Gross: {money(selectedMaster.paidAmount)} · Refunded: {money(selectedMaster.refundedAmount)}
                  </div>
                </div>
                <div className="qr-meta-box">
                  <div className="text-muted" style={{ fontSize: '12px' }}>Remaining / Status</div>
                  <strong className={Number(selectedMaster.remainingAmount) > 0 ? 'text-danger' : ''}>
                    {money(selectedMaster.remainingAmount)}
                  </strong>
                  <div><span className={`badge ${badgeClassFor(selectedMaster.status)}`}>{selectedMaster.status}</span></div>
                </div>
              </div>

              {selectedMaster.split && (
                <div style={{ marginBottom: '20px' }}>
                  <h4 style={{ marginBottom: '8px' }}>
                    Split Participant Allocations ({selectedMaster.split.splitReference})
                  </h4>
                  <div className="table-wrapper">
                    <table className="data-table">
                      <thead>
                        <tr>
                          <th>Alloc ID</th>
                          <th>Participant</th>
                          <th>Type</th>
                          <th>Allocated</th>
                          <th>Paid</th>
                          <th>Latest Payment</th>
                          <th>Status</th>
                        </tr>
                      </thead>
                      <tbody>
                        {selectedMaster.split.allocations.map((a) => (
                          <tr key={a.allocationId}>
                            <td className="font-mono">#{a.allocationId}</td>
                            <td><strong>{a.participantName}</strong></td>
                            <td>{a.participantType}</td>
                            <td><strong>{money(a.allocationAmount)}</strong></td>
                            <td className="text-success">{money(a.paidAmount)}</td>
                            <td className="font-mono">{a.latestPaymentId ? `#${a.latestPaymentId}` : '—'}</td>
                            <td><span className={`badge ${badgeClassFor(a.status)}`}>{a.status}</span></td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </div>
              )}

              <div>
                <h4 style={{ marginBottom: '8px', display: 'flex', alignItems: 'center', gap: '6px' }}>
                  <Clock size={16} /> Complete Payment Attempt History ({selectedMaster.attempts?.length || 0})
                </h4>
                <div className="table-wrapper">
                  <table className="data-table">
                    <thead>
                      <tr>
                        <th>Attempt #</th>
                        <th>Payment ID</th>
                        <th>Parent #</th>
                        <th>Gateway / Method</th>
                        <th>Amount</th>
                        <th>Status</th>
                        <th>Provider / Order Ref</th>
                        <th>Initiated</th>
                        <th>Completed</th>
                        <th>Failure Reason</th>
                        <th>Receipt</th>
                      </tr>
                    </thead>
                    <tbody>
                      {!selectedMaster.attempts?.length ? (
                        <tr><td colSpan="11" className="table-empty">No payment attempts yet.</td></tr>
                      ) : (
                        selectedMaster.attempts.map((att) => (
                          <tr key={att.attemptId}>
                            <td className="font-mono"><strong>#{att.attemptNumber}</strong></td>
                            <td className="font-mono">#{att.paymentId}</td>
                            <td className="font-mono text-muted">{att.parentAttemptId ? `Att #${att.parentAttemptId}` : '—'}</td>
                            <td>
                              <strong>{att.gatewayProvider || '—'}</strong>
                              <div className="text-muted" style={{ fontSize: '11px' }}>{att.paymentMethod || '—'}</div>
                            </td>
                            <td>
                              <strong>{money(att.attemptAmount)}</strong>
                              {Number(att.refundedAmount) > 0 && (
                                <div style={{ fontSize: '11px', color: '#b45309' }}>
                                  Refunded: {money(att.refundedAmount)}
                                </div>
                              )}
                            </td>
                            <td><span className={`badge ${badgeClassFor(att.status)}`}>{att.status}</span></td>
                            <td className="font-mono" style={{ fontSize: '12px' }}>
                              <div>{att.merchantOrderRef || '—'}</div>
                              {att.providerTransactionRef && (
                                <div className="text-muted">Txn: {att.providerTransactionRef}</div>
                              )}
                              {att.providerMasterRef && (
                                <div className="text-muted">ExtMaster: {att.providerMasterRef}</div>
                              )}
                            </td>
                            <td style={{ fontSize: '12px' }}>{formatDate(att.initiatedAt)}</td>
                            <td style={{ fontSize: '12px' }}>{att.completedAt ? formatDate(att.completedAt) : '—'}</td>
                            <td style={{ fontSize: '12px', maxWidth: '180px' }}>{att.failureReason || '—'}</td>
                            <td>
                              <button
                                className="btn-sm"
                                onClick={() => navigate(`/receipt/${att.paymentId}`)}
                              >
                                <FileText size={13} style={{ display: 'inline', verticalAlign: -2 }} /> Receipt
                              </button>
                            </td>
                          </tr>
                        ))
                      )}
                    </tbody>
                  </table>
                </div>
              </div>
            </>
          )}
        </div>
      )}
    </div>
  )
}
